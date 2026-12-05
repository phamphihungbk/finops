#!/usr/bin/env bash
set -euo pipefail

settings=.env.local
compose=(docker compose --env-file gradle/postgres.env)

doctor() {
  local java=java
  if [[ -n ${JAVA_HOME:-} ]]; then java="$JAVA_HOME/bin/java"; fi
  if ! "$java" -version 2>&1 | grep -Eq 'version "21([."+]|$)'; then
    echo 'Java 21 is required. Set JAVA_HOME or put Java 21 on PATH.' >&2
    return 1
  fi
  for tool in docker openssl; do
    command -v "$tool" >/dev/null || { echo "$tool is required for local development" >&2; return 1; }
  done
  docker info --format '{{.ServerVersion}}' >/dev/null
  docker compose version >/dev/null
}

setup() {
  doctor
  if [[ ! -e $settings ]]; then
    (umask 077; set -o noclobber; printf 'export FINOPS_LOCAL_AUTH_KEY=%s\n' "$(openssl rand -base64 32)" > "$settings")
  fi
  chmod 600 "$settings"
}

case "${1:-}" in
  doctor) doctor ;;
  setup) setup ;;
  dev)
    setup
    source "$settings"
    "${compose[@]}" up -d --wait
    exec ./gradlew bootRun --args='--spring.profiles.active=local'
    ;;
  infra-up|infra-status|infra-down)
    if [[ -f $settings ]]; then source "$settings"; fi
    case "$1" in
      infra-up) "${compose[@]}" up -d --wait ;;
      infra-status) "${compose[@]}" ps ;;
      infra-down) "${compose[@]}" down ;;
    esac
    ;;
  *) exit 2 ;;
esac
