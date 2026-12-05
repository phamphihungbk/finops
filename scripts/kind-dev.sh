#!/usr/bin/env bash
set -euo pipefail

: "${KIND_CLUSTER:=finops}" "${KIND_NAMESPACE:=finops}" "${KIND_STATE:=.finops-kind/$KIND_CLUSTER}" "${IMAGE:=auto}"
: "${KIND_AUTOSCALING:=false}" "${KIND_DB_POOL:=6}" "${KIND_ROLLOUT_TIMEOUT:=150s}"
source gradle/postgres.env
POSTGRES_IMAGE=$FINOPS_POSTGRES_IMAGE
context="kind-$KIND_CLUSTER"
kubeconfig="$KIND_STATE/kubeconfig"

fail() { printf '%s\n' "$*" >&2; exit 1; }
kube() { kubectl --kubeconfig "$kubeconfig" --context "$context" --namespace "$KIND_NAMESPACE" "$@"; }
chart() { helm --kubeconfig "$kubeconfig" --kube-context "$context" --namespace "$KIND_NAMESPACE" "$@"; }

check_scope() {
  [[ $KIND_CLUSTER =~ ^[a-z][a-z0-9-]*$ && $KIND_NAMESPACE =~ ^[a-z][a-z0-9-]*$ ]] || fail 'Invalid Kind name or namespace'
  for tool in docker kind kubectl helm openssl python3; do
    command -v "$tool" >/dev/null || fail "$tool is required for Kind targets"
  done
}

refresh_scope() {
  kind get clusters | grep -Fxq "$KIND_CLUSTER" || fail "Kind cluster $KIND_CLUSTER does not exist"
  mkdir -p "$KIND_STATE"
  local next
  next=$(mktemp "$KIND_STATE/kubeconfig.XXXXXX")
  if ! kind get kubeconfig --name "$KIND_CLUSTER" > "$next" ||
    [[ $(kubectl --kubeconfig "$next" config current-context) != "$context" ]]; then
    rm -f "$next"
    fail "Cannot verify Kind context $context"
  fi
  mv "$next" "$kubeconfig"
}

secret() {
  local name=$1
  shift
  if [[ -z $(kube get secret "$name" --ignore-not-found -o name) ]]; then
    printf '%s\n' "$@" | kube create secret generic "$name" --from-env-file=/dev/stdin >/dev/null
  fi
}

install_infra() {
  local options=()
  if [[ -n ${KIND_INFRA_VALUES:-} ]]; then options=(-f "$KIND_INFRA_VALUES"); fi
  chart upgrade --install finops-infra deploy/charts/finops-infra "${options[@]+${options[@]}}" --wait --timeout 180s
}

cluster_up() {
  mkdir -p "$KIND_STATE"
  if ! kind get clusters | grep -Fxq "$KIND_CLUSTER"; then
    kind create cluster --name "$KIND_CLUSTER" --kubeconfig "$kubeconfig" --wait 120s
  fi
  refresh_scope
  if [[ -z $(kube get namespace "$KIND_NAMESPACE" --ignore-not-found -o name) ]]; then
    kube create namespace "$KIND_NAMESPACE"
  fi
  for role in admin migration runtime completion notifications; do
    secret "finops-db-$role" "password=$(openssl rand -hex 32)"
  done
  secret finops-kind-auth "key=$(openssl rand -base64 32)"
  secret finops-broker "cluster_id=$(openssl rand -base64 16 | tr '+/' '-_' | tr -d '=')" \
    "admin=$(openssl rand -hex 32)" "publisher=$(openssl rand -hex 32)" \
    "completion=$(openssl rand -hex 32)" "notifications=$(openssl rand -hex 32)"
  install_infra
}

image_build() {
  local jar=build/libs/finops.jar checksum migration_set build_digest existing
  [[ -f $jar ]] || fail "Run make build to produce $jar"
  command -v python3 >/dev/null || fail "Python 3 is required to identify the release image"
  read -r checksum migration_set build_digest < <(python3 - "$jar" <<'PYTHON'
import hashlib
from pathlib import Path
import sys
import zipfile

path = Path(sys.argv[1])
with path.open('rb') as binary:
    checksum = hashlib.sha256()
    for chunk in iter(lambda: binary.read(1024 * 1024), b''):
        checksum.update(chunk)
with zipfile.ZipFile(path) as jar:
    prefix = 'BOOT-INF/classes/db/migration/'
    names = sorted(name for name in jar.namelist() if name.startswith(prefix) and name.endswith('.sql'))
    if not names:
        sys.exit('No Flyway migrations in the runtime JAR')
    manifest = ''.join(f'{name} {hashlib.sha256(jar.read(name)).hexdigest()}\n' for name in names)
migration_set = hashlib.sha256(manifest.encode()).hexdigest()
build_digest = hashlib.sha256(checksum.digest() + Path('Dockerfile').read_bytes()).hexdigest()
print(checksum.hexdigest(), migration_set, build_digest)
PYTHON
)
  if [[ $IMAGE == auto ]]; then IMAGE="finops:${build_digest:0:20}"; fi
  validate_image
  if existing=$(docker image inspect --format '{{ index .Config.Labels "finops.runtime-build" }}' "$IMAGE" 2>/dev/null); then
    [[ $existing == "$build_digest" ]] || fail "Image tag $IMAGE already identifies a different runtime build"
    printf 'Using existing runtime image %s\n' "$IMAGE"
  else
    docker build --build-arg "FINOPS_JAR=$jar" --label "finops.jar-sha256=$checksum" \
      --label "finops.migration-set=$migration_set" --label "finops.runtime-build=$build_digest" -t "$IMAGE" .
  fi
  mkdir -p "$KIND_STATE"
  printf '%s\n' "$IMAGE" > "$KIND_STATE/image"
}

validate_image() {
  [[ $IMAGE =~ ^[a-z0-9][a-zA-Z0-9./_-]*:[a-zA-Z0-9_][a-zA-Z0-9_.-]*$ && $IMAGE != *:latest ]] || fail 'Use an immutable image tag other than latest'
}

resolve_image() {
  if [[ $IMAGE == auto ]]; then
    [[ -s $KIND_STATE/image ]] || fail 'Run make image-build or specify IMAGE'
    IMAGE=$(cat "$KIND_STATE/image")
  fi
  validate_image
}

job_wait() {
  local job=$1 seconds=$2 condition
  while (( seconds > 0 )); do
    condition=$(kube get job "$job" -o 'jsonpath={.status.conditions[?(@.status=="True")].type}')
    case "$condition" in
      *Complete*) return 0 ;;
      *Failed*) break ;;
    esac
    sleep 2
    seconds=$((seconds - 2))
  done
  kube describe job "$job" >&2 || true
  return 1
}

render_job() {
  JOB=$1 IMAGE=$IMAGE POSTGRES_IMAGE=$POSTGRES_IMAGE python3 -c \
    'import os, string, sys; print(string.Template(sys.stdin.read()).substitute(os.environ))' < "$2"
}

migrate() {
  local job="finops-migrate-$(openssl rand -hex 6)"
  kube create configmap "$job" --from-file=deploy/jobs/provision.sql --from-file=deploy/jobs/grants.sh \
    --from-file=scripts/grant-ledger-runtime.sql --from-file=scripts/grant-outbox-runtime.sql \
    --from-file=scripts/grant-outbox-recovery-runtime.sql --from-file=scripts/grant-risk-runtime.sql \
    --from-file=scripts/grant-transfer-completion-runtime.sql --from-file=scripts/grant-event-recovery-operators.sql \
    --from-file=scripts/grant-notifications.sql
  render_job "$job" deploy/jobs/migrate.yaml | kube create -f -
  if job_wait "$job" 115; then
    kube delete configmap "$job" >/dev/null
    printf 'Verified migration and grants Job %s\n' "$job"
  else
    for container in provision-logins migrate grants; do kube logs "job/$job" -c "$container" --tail=35 >&2 || true; done
    fail "Migration and grants Job $job failed; app rollout blocked"
  fi
}

check_budget() {
  local capacity reserved per_pod
  [[ $KIND_DB_POOL =~ ^[1-9][0-9]{0,2}$ ]] || fail 'KIND_DB_POOL must be a positive integer'
  read -r capacity reserved < <(kube exec finops-postgres-0 -- psql -X -U postgres -d finops -At -F ' ' \
    -c "SELECT current_setting('max_connections'), current_setting('superuser_reserved_connections')")
  per_pod=$((KIND_DB_POOL + 2 + 2))
  (( 4 * per_pod + 8 <= capacity - reserved )) || \
    fail "Insufficient PostgreSQL connections: four pods × $per_pod plus 8 for migration/operator exceeds $((capacity - reserved))"
  printf 'PostgreSQL connection budget: 4 × %s + 8 within %s usable connections\n' "$per_pod" "$((capacity - reserved))"
}

compatibility() {
  local prior_revision=$1 prior_image=$2 prior_schema=$3 target_schema=$4
  if [[ -n ${KIND_COMPATIBILITY_RECORD:-} ]] && python3 - "$KIND_COMPATIBILITY_RECORD" "$prior_revision" "$prior_image" "$prior_schema" "$target_schema" <<'PY'
import json
import sys

path, revision, image, old, target = sys.argv[1:]
try:
    with open(path) as evidence:
        record = json.load(evidence)
except (OSError, ValueError) as error:
    sys.exit(f"Cannot read compatibility record: {error}")
expected = {
    "helmRevision": int(revision),
    "runningImage": image,
    "runningMigrationSet": old,
    "targetMigrationSet": target,
}
if not isinstance(record, dict):
    sys.exit("Compatibility record must be a JSON object")
if type(record.get("helmRevision")) is not int or any(record.get(key) != value for key, value in expected.items()):
    sys.exit("Compatibility record does not match the running revision and target migration set")
if record.get("servingAndRollbackCompatible") is not True:
    sys.exit("Compatibility record must confirm both serving and rollback compatibility")
evidence = record.get("evidence")
if not isinstance(evidence, str) or not evidence.strip():
    sys.exit("Compatibility record must cite the verification evidence")
PY
  then return 0
  fi
  fail "Compatibility record required before migration ($prior_revision $prior_image $prior_schema -> $target_schema); use the separately approved cutover for incompatible changes"
}

deploy() {
  local target_schema prior_revision prior_image prior_schema history values pending
  resolve_image
  target_schema=$(docker image inspect --format '{{ index .Config.Labels "finops.migration-set" }}' "$IMAGE")
  [[ $target_schema =~ ^[a-f0-9]{64}$ ]] || fail 'The app image must carry its packaged Flyway migration-set label'
  kube create configmap finops-deploy-lock --from-literal=state=running >/dev/null ||
    fail 'Another deployment is running or its lock needs inspection'
  trap 'kube delete configmap finops-deploy-lock --ignore-not-found >/dev/null' EXIT
  pending=$(kube get configmap finops-schema-attempt --ignore-not-found -o 'jsonpath={.data.pending}')
  if [[ -n $pending && $pending != "$target_schema" ]]; then
    fail "The last migration and grants attempt for $pending is unresolved. Inspect its Job and Flyway history before changing the target."
  fi
  history=$(chart list --all --filter '^finops$' -o json)
  prior_revision=$(python3 -c 'import json,sys; print(next((r["revision"] for r in json.load(sys.stdin) if r["status"] == "deployed"), ""))' <<< "$history")
  if [[ -n $prior_revision ]]; then
    prior_image=$(kube get deployment finops -o 'jsonpath={.spec.template.spec.containers[0].image}')
    prior_schema=$(kube get deployment finops -o 'jsonpath={.metadata.annotations.finops\.dev/migration-set}')
    if [[ $prior_schema != "$target_schema" ]]; then
      compatibility "$prior_revision" "$prior_image" "$prior_schema" "$target_schema"
    fi
  elif [[ $history != '[]' ]]; then
    fail 'No eligible deployed revision. Inspect the failed release and explicitly undeploy before retrying.'
  fi
  install_infra
  check_budget
  values=$(chart get values finops-infra --all -o json)
  local topic completion_group notification_group replicas=2
  read -r topic completion_group notification_group < <(python3 -c \
    'import json,sys; v=json.load(sys.stdin); print(v["topic"],v["completionGroup"],v["notificationGroup"])' <<< "$values")
  if [[ $KIND_AUTOSCALING == true ]]; then
    kube get --raw /apis/metrics.k8s.io/v1beta1/nodes >/dev/null || fail 'Install the Kind metrics service before enabling autoscaling'
    # Keep the existing HPA target during upgrades without defaulting the Deployment to one replica.
    if [[ $(kube get deployment finops --ignore-not-found -o 'jsonpath={.spec.replicas}') == 3 ]]; then
      replicas=3
    fi
  elif [[ $KIND_AUTOSCALING != false ]]; then
    fail 'KIND_AUTOSCALING must be true or false'
  fi
  kube create configmap finops-schema-attempt --from-literal="pending=$target_schema" \
    --dry-run=client -o yaml | kube apply -f - >/dev/null
  migrate
  if [[ -n $prior_revision && $prior_schema != "$target_schema" ]]; then
    kube annotate deployment finops "finops.dev/migration-set=$target_schema" --overwrite
  fi
  kube delete configmap finops-schema-attempt >/dev/null
  if chart upgrade --install finops deploy/charts/finops --wait --timeout "$KIND_ROLLOUT_TIMEOUT" \
    --set-string "image=$IMAGE,migrationSet=$target_schema,topic=$topic,completionGroup=$completion_group,notificationGroup=$notification_group" \
    --set "databasePool=$KIND_DB_POOL,autoscaling=$KIND_AUTOSCALING,replicas=$replicas" &&
    kube rollout status deployment/finops --timeout="$KIND_ROLLOUT_TIMEOUT"; then
    return 0
  fi
  if [[ -n $prior_revision ]]; then
    chart rollback finops "$prior_revision" --wait --timeout 150s || fail 'Deployment failed and compatible app rollback failed'
    kube annotate deployment finops "finops.dev/migration-set=$target_schema" --overwrite
    fail "Deployment failed. Restored compatible app revision $prior_revision."
  fi
  fail 'Deployment failed. No eligible previous app revision exists.'
}

metrics_up() {
  local manifest="$KIND_STATE/metrics-server-v0.9.1.yaml"
  if [[ ! -s $manifest ]]; then
    command -v curl >/dev/null || fail "curl is required for the Kind metrics service"
    curl -fsSL --max-time 40 https://github.com/kubernetes-sigs/metrics-server/releases/download/v0.9.1/components.yaml -o "$manifest.part"
    mv "$manifest.part" "$manifest"
  fi
  printf '%s  %s\n' 3c7f57cdbee0f57fb0259a150e8f6d6cb4f29d72d1aa5dce8803151dd6d4c2a1 "$manifest" |
    shasum -a 256 -c -
  # Kind's kubelet serving certificate lacks the required CA and node address.
  sed '/- --kubelet-preferred-address-types=/a\
        - --kubelet-insecure-tls
' "$manifest" | kubectl --kubeconfig "$kubeconfig" --context "$context" apply -f -
  kube -n kube-system rollout status deployment/metrics-server --timeout=100s
  kube wait apiservice/v1beta1.metrics.k8s.io --for=condition=Available --timeout=60s
}

case "${1:-}" in
  image-build) image_build ;;
  cluster-up) check_scope; cluster_up ;;
  cluster-down) check_scope; kind delete cluster --name "$KIND_CLUSTER" --kubeconfig "$kubeconfig" ;;
  image-load|deploy|status|logs|port-forward|undeploy|metrics-up|k8s-verify)
    check_scope
    refresh_scope
    case "$1" in
      image-load) resolve_image; kind load docker-image "$IMAGE" --name "$KIND_CLUSTER" ;;
      deploy) deploy ;;
      status) chart list; kube get deployment,statefulset,pod,job,service,hpa,pvc ;;
      logs) kube logs -l app=finops --all-containers --prefix --tail=150 ;;
      port-forward) exec kubectl --kubeconfig "$kubeconfig" --context "$context" -n "$KIND_NAMESPACE" port-forward --address 127.0.0.1 service/finops "${KIND_HTTP_PORT:-8080}:8080" ;;
      undeploy) chart uninstall finops --wait --timeout 120s ;;
      metrics-up) metrics_up ;;
      k8s-verify) metrics_up; python3 scripts/kind-verify.py "$kubeconfig" "$context" "$KIND_NAMESPACE" ;;
    esac
    ;;
  *) fail 'Unknown Kind command' ;;
esac
