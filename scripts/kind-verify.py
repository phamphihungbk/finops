"""Run disruptive Phase 7.1 checks in a dedicated, disposable Kind namespace."""
import base64
import hashlib
import hmac
import json
import os
from pathlib import Path
import string
import subprocess
import sys
import time
import uuid

CLIENT_IMAGE = "python:3.13-alpine@sha256:9ef1a599f863231c3d91e941389bfdc4a2d6070557243d54df1a4e57015b960e"
SERVICE = "http://finops:8080"
HEALTH = "/actuator/health/"
CLIENT = """import json, sys, urllib.error, urllib.request
url, method, data, headers = json.load(sys.stdin)
req = urllib.request.Request(url, data=data.encode() if data else None, headers=headers, method=method)
try:
    with urllib.request.urlopen(req, timeout=5) as response:
        print(json.dumps([response.status, response.read().decode(), response.headers.get('Idempotency-Replayed')]))
except urllib.error.HTTPError as error:
    print(json.dumps([error.code, error.read().decode(), None]))
"""
TRAFFIC = """import concurrent.futures, json, os, sys, time, urllib.request
url, duration, parallel, token = json.load(sys.stdin)
deadline = time.monotonic() + duration
def loop():
    good = failures = 0
    while time.monotonic() < deadline and not os.path.exists('/tmp/stop'):
        request = urllib.request.Request(url, headers={'Authorization': 'Bearer ' + token} if token else {})
        try:
            with urllib.request.urlopen(request, timeout=4) as response:
                response.read()
                good += 1
        except Exception as error:
            if failures < 3:
                print(f"Traffic request failed: {error!r}", file=sys.stderr)
            failures += 1
        if parallel == 1:
            time.sleep(0.1)
    return good, failures
with concurrent.futures.ThreadPoolExecutor(max_workers=parallel) as workers:
    results = list(workers.map(lambda _: loop(), range(parallel)))
print(json.dumps([sum(r[i] for r in results) for i in range(2)]))
"""


class Cluster:
    def __init__(self, kubeconfig, context, namespace):
        self.kube_cmd = ["kubectl", "--kubeconfig", kubeconfig, "--context", context, "-n", namespace]
        self.helm_cmd = ["helm", "--kubeconfig", kubeconfig, "--kube-context", context, "-n", namespace]
        self.client = "finops-verify-" + uuid.uuid4().hex[:8]

    def kube(self, *args, data=None, check=True):
        return subprocess.run(
            [*self.kube_cmd, *args], input=data, text=True, stdout=subprocess.PIPE,
            check=check, timeout=160,
        ).stdout.strip()

    def helm(self, *args):
        return subprocess.check_output([*self.helm_cmd, *args], text=True, timeout=180)

    def deploy(self, **overrides):
        subprocess.run(["bash", "scripts/kind-dev.sh", "deploy"], check=True, env={**os.environ, **overrides})

    def sql(self, query):
        return self.kube("exec", "finops-postgres-0", "--", "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
                         "-U", "postgres", "-d", "finops", "-c", query)

    def probe(self, path, status, *, host=SERVICE, method="GET", token=None, body=None, key=None):
        headers = {}
        if token:
            headers["Authorization"] = "Bearer " + token
        if body is not None:
            headers["Content-Type"] = "application/json"
        if key:
            headers["Idempotency-Key"] = key
        data = json.dumps([host + path, method, json.dumps(body) if body is not None else None, headers])
        output = self.kube("exec", "-i", self.client, "--", "python3", "-c", CLIENT, data=data)
        actual, response, replayed = json.loads(output)
        assert actual == status, (path, status, actual, response)
        return (json.loads(response) if response else None), replayed

    def pods(self):
        items = json.loads(self.kube("get", "pods", "-l", "app=finops", "-o", "json"))["items"]
        return [pod for pod in items if not pod["metadata"].get("deletionTimestamp")]

    def ready(self):
        return sum(
            any(c["type"] == "Ready" and c["status"] == "True" for c in p["status"].get("conditions", []))
            for p in self.pods()
        )

    def traffic(self, seconds, parallel=1, token="", path=HEALTH + "liveness"):
        traffic = subprocess.Popen(
            [*self.kube_cmd, "exec", "-i", self.client, "--", "python3", "-c", TRAFFIC],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
        )
        traffic.stdin.write(json.dumps([SERVICE + path, seconds, parallel, token]))
        traffic.stdin.close()
        traffic.stdin = None
        return traffic

    def broker(self, command, *args, principal="admin", record=None, expect=True):
        script = '''
            set -eu
            principal=$1
            tool=$2
            shift 2
            password=$(printenv "$principal")
            file=$(mktemp)
            trap 'rm -f "$file"' EXIT
            printf '%s\n' 'security.protocol=SASL_PLAINTEXT' 'sasl.mechanism=PLAIN' \
              "sasl.jaas.config=org.apache.kafka.common.security.plain.PlainLoginModule required username=\\"$principal\\" password=\\"$password\\";" \
              'default.api.timeout.ms=6000' 'request.timeout.ms=5000' > "$file"
            case "$tool" in
              console-producer) option=--producer.config; endpoint=--bootstrap-server ;;
              *) option=--command-config; endpoint=--bootstrap-server ;;
            esac
            "/opt/kafka/bin/kafka-$tool.sh" "$endpoint" finops-kafka:9092 "$option" "$file" "$@"
        '''
        result = subprocess.run(
            [*self.kube_cmd, "exec", "-i", "finops-kafka-0", "--", "sh", "-ec", script, "--",
             principal, command, *args], input=record, text=True, capture_output=True, timeout=45,
        )
        if expect:
            assert result.returncode == 0, result.stderr
        return result.stdout.strip(), result.stderr

    def broker_state(self, groups, topic):
        offsets, _ = self.broker("get-offsets", "--topic", topic)
        positions = {}
        for group in groups:
            result, _ = self.broker("consumer-groups", "--describe", "--group", group)
            positions[group] = sorted(
                (line.split()[2], int(line.split()[3]))
                for line in result.splitlines()
                if line.split()[:2] == [group, topic] and line.split()[3].isdigit()
            )
            if not positions[group]:
                return None
        return sorted(offsets.splitlines()), positions


def until(description, predicate, timeout=150):
    expires = time.monotonic() + timeout
    while time.monotonic() < expires:
        if result := predicate():
            return result
        time.sleep(2)
    raise RuntimeError(f"Timed out: {description}")


def token(key, scope, subject=None, expired=False):
    def encode(data):
        return base64.urlsafe_b64encode(data).rstrip(b"=")
    now = int(time.time())
    header = encode(b'{"alg":"HS256","typ":"JWT"}')
    claims = encode(json.dumps({
        "iss": "urn:finops:local", "aud": ["finops"], "sub": subject or str(uuid.uuid4()),
        "iat": now - 600 if expired else now, "exp": now - 300 if expired else now + 300,
        "scope": f"accounts:{scope}",
    }).encode())
    message = header + b"." + claims
    return (message + b"." + encode(hmac.digest(key, message, hashlib.sha256))).decode()


def fixture(cluster, key, customer):
    admin = token(key, "admin")
    ids = []
    for _ in range(2):
        data, _ = cluster.probe("/api/v1/accounts", 201, method="POST", token=customer, body={"currency": "EUR"})
        account = str(uuid.UUID(data["id"]))
        cluster.probe(f"/api/v1/accounts/{account}/activate", 200, method="POST", token=admin)
        ids.append(account)
    deployment = json.loads(cluster.kube("get", "deployment", "finops", "-o", "json"))
    image = deployment["spec"]["template"]["spec"]["containers"][0]["image"]
    job = "finops-fund-" + uuid.uuid4().hex[:12]
    ref = str(uuid.uuid4())
    manifest = string.Template(Path("deploy/jobs/fund.yaml").read_text()).substitute(
        JOB=job, IMAGE=image, ACCOUNT=ids[0], REFERENCE=ref,
    )
    cluster.kube("create", "-f", "-", data=manifest)
    try:
        until("fixture Job completes", lambda: cluster.kube("get", "job", job, "-o", "jsonpath={.status.succeeded}") == "1", 105)
    finally:
        print(cluster.kube("logs", f"job/{job}", "--tail=6", check=False), flush=True)
    assert cluster.sql(f"SELECT count(*) FROM finops.journal_entry WHERE business_reference='{ref}'") == "1"
    print("KD-32: Ledger funding fixture committed one journal entry", flush=True)
    return ids


def transfer_body(ids):
    return dict(
        sourceAccountId=ids[0], destinationAccountId=ids[1], currency="EUR", amount="1.00",
        reference=str(uuid.uuid4()),
    )


def check_authentication(cluster, key, customer, ids):
    for pod in cluster.pods():
        host = f"http://{pod['status']['podIP']}:8080"
        cluster.probe(f"/api/v1/accounts/{ids[0]}", 200, token=customer, host=host)
    body = transfer_body(ids)
    command = str(uuid.uuid4())
    attempts = (
        (None, 401),
        (token(b"x" * 32, "customer"), 401),
        (token(key, "customer", expired=True), 401),
        (token(key, "admin"), 403),
        (token(key, "customer"), 404),
    )
    for credential, expected in attempts:
        cluster.probe("/api/v1/transfers", expected, method="POST", token=credential, body=body, key=command)
    assert cluster.sql(f"SELECT count(*) FROM finops.transfer WHERE business_reference='{body['reference']}'") == "0"
    print("KD-16/KD-17: both replicas accepted the shared key; rejected transfer requests committed no transfer", flush=True)


def transfer(cluster, customer, ids):
    command = str(uuid.uuid4())
    body = transfer_body(ids)
    response, replayed = cluster.probe("/api/v1/transfers", 201, method="POST", token=customer, body=body, key=command)
    duplicate, replay_header = cluster.probe("/api/v1/transfers", 201, method="POST", token=customer, body=body, key=command)
    assert duplicate == response and replayed is None and replay_header == "true"
    return str(uuid.UUID(response["id"]))


def delivered(cluster, transfer_id):
    sql = f"""
        SELECT o.event_id FROM finops.transfer t
        JOIN finops.journal_entry j ON j.id=t.journal_entry_id AND j.sealed
        JOIN finops.outbox_event o ON o.transfer_id=t.id AND o.occurred_at=t.completed_at
        JOIN finops_delivery.transfer_completion c ON c.transfer_id=t.id AND c.event_id=o.event_id
        JOIN finops_delivery.consumer_receipt cr ON cr.event_id=o.event_id
        JOIN finops_notifications.notification n ON n.transfer_id=t.id AND n.event_id=o.event_id
        JOIN finops_notifications.consumer_receipt nr ON nr.event_id=o.event_id
        WHERE t.id='{transfer_id}' AND o.published_at IS NOT NULL
    """
    event = until(f"both Kafka group effects for {transfer_id}", lambda: cluster.sql(sql))
    return str(uuid.UUID(event))


def check_probes(cluster, customer, ids):
    original = {p["metadata"]["uid"]: p["status"]["containerStatuses"][0]["restartCount"] for p in cluster.pods()}
    try:
        cluster.kube("scale", "statefulset/finops-postgres", "--replicas=0")
        until("PostgreSQL loss makes both replicas unready", lambda: cluster.ready() == 0)
        for pod in cluster.pods():
            cluster.probe(HEALTH + "liveness", 200, host=f"http://{pod['status']['podIP']}:8080")
    finally:
        cluster.kube("scale", "statefulset/finops-postgres", "--replicas=1")
    until("PostgreSQL recovery", lambda: cluster.ready() == 2)
    assert original == {p["metadata"]["uid"]: p["status"]["containerStatuses"][0]["restartCount"] for p in cluster.pods()}
    print("KD-26: both replicas lost readiness, remained live, and recovered without restarting", flush=True)
    try:
        cluster.kube("scale", "statefulset/finops-kafka", "--replicas=0")
        until("Kafka pod removed", lambda: not cluster.kube("get", "pod", "finops-kafka-0", "--ignore-not-found", "-o", "name"))
        for path in ("readiness", "liveness"):
            cluster.probe(HEALTH + path, 200)
        interrupted = transfer(cluster, customer, ids)
        assert cluster.sql(f"SELECT count(*) FROM finops.outbox_event WHERE transfer_id='{interrupted}' AND published_at IS NULL") == "1"
        until("committed outbox claim", lambda: cluster.sql(
            f"SELECT lease_token FROM finops.outbox_event WHERE transfer_id='{interrupted}' AND published_at IS NULL"
        ), 75)
        cluster.kube("rollout", "restart", "deployment/finops")
        cluster.kube("rollout", "status", "deployment/finops", "--timeout=120s")
        print("KD-27: live and ready with Kafka offline; transfer committed with a pending event", flush=True)
    finally:
        cluster.kube("scale", "statefulset/finops-kafka", "--replicas=1")
    event = delivered(cluster, interrupted)
    assert int(cluster.sql(f"SELECT attempt_count FROM finops.outbox_event WHERE event_id='{event}'")) >= 2
    print(f"KD-29: interrupted claimed event {event} reached both groups with one committed effect each", flush=True)


def check_rollout(cluster):
    old_uids = {p["metadata"]["uid"] for p in cluster.pods()}
    traffic = cluster.traffic(150)
    try:
        time.sleep(2)
        cluster.kube("rollout", "restart", "deployment/finops")
        cluster.kube("rollout", "status", "deployment/finops", "--timeout=120s")
        assert old_uids.isdisjoint(p["metadata"]["uid"] for p in cluster.pods())
    finally:
        cluster.kube("exec", cluster.client, "--", "touch", "/tmp/stop")
        output, _ = traffic.communicate(timeout=10)
        cluster.kube("exec", cluster.client, "--", "rm", "-f", "/tmp/stop")
    good, failures = json.loads(output)
    assert good >= 10 and failures == 0, (good, failures)
    print(f"KD-28: ClusterIP traffic across replica replacement: {good} successful requests, {failures} failures", flush=True)


def check_scaling(cluster, key):
    cluster.deploy(KIND_AUTOSCALING="true")
    until("two ready replicas with HPA", lambda: cluster.ready() == 2)
    traffic = cluster.traffic(180, 32, token(key, "customer"), "/api/v1/accounts")
    try:
        until("CPU HPA scales to three ready replicas", lambda: cluster.ready() == 3, 170)
    finally:
        cluster.kube("exec", cluster.client, "--", "touch", "/tmp/stop")
        output, _ = traffic.communicate(timeout=12)
        cluster.kube("exec", cluster.client, "--", "rm", "-f", "/tmp/stop")
    good, _ = json.loads(output)
    assert good > 0
    until("CPU HPA returns to two ready replicas", lambda: cluster.ready() == 2 and len(cluster.pods()) == 2, 200)
    print(f"KD-30: CPU HPA scaled 2 → 3 → 2 under {good} authenticated requests", flush=True)


def main():
    if not __debug__:
        raise RuntimeError("Run acceptance verification with Python assertions enabled")
    cluster = Cluster(*sys.argv[1:])
    if cluster.ready() != 2:
        raise RuntimeError("Start a dedicated Kind environment with two ready FinOps replicas")
    cluster.kube("run", cluster.client, f"--image={CLIENT_IMAGE}", "--restart=Never", "--command", "--", "sleep", "1800")
    try:
        cluster.kube("wait", "--for=condition=Ready", "pod/" + cluster.client, "--timeout=100s")
        key = base64.b64decode(base64.b64decode(cluster.kube("get", "secret", "finops-kind-auth", "-o", "jsonpath={.data.key}")))
        subject = str(uuid.uuid4())
        customer = token(key, "customer", subject)
        ids = fixture(cluster, key, customer)
        check_authentication(cluster, key, customer, ids)
        transfer_id = transfer(cluster, customer, ids)
        event_id = delivered(cluster, transfer_id)
        print(f"KD-33: transfer {transfer_id} committed; both groups persisted event {event_id}", flush=True)
        check_probes(cluster, token(key, "customer", subject), ids)
        check_rollout(cluster)
        check_scaling(cluster, key)
        settings = json.loads(cluster.helm("get", "values", "finops-infra", "--all", "-o", "json"))
        groups = [settings["completionGroup"], settings["notificationGroup"]]
        topic = settings["topic"]
        before = until("broker offsets committed", lambda: cluster.broker_state(groups, topic))
        uid = cluster.kube("get", "secret", "finops-kind-auth", "-o", "jsonpath={.metadata.uid}")
        cluster.helm("uninstall", "finops", "--wait", "--timeout", "120s")
        assert cluster.kube("get", "secret", "finops-kind-auth", "-o", "jsonpath={.metadata.uid}") == uid
        assert delivered(cluster, transfer_id) == event_id
        assert cluster.broker_state(groups, topic) == before
        cluster.deploy(KIND_AUTOSCALING="false")
        assert delivered(cluster, transfer_id) == event_id
        assert cluster.broker_state(groups, topic) == before
        print("KD-13/KD-15/KD-34: reload retained broker end offsets, group offsets, database effect and signing Secret", flush=True)
    finally:
        cluster.kube("delete", "pod", cluster.client, "--ignore-not-found", "--wait=false", check=False)


if __name__ == "__main__":
    main()
