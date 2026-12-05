# FinOps

FinOps is a simulated banking backend and a hands-on Kotlin/JVM and Spring learning project. Phase 2 provides authenticated account creation, owner reads, and administrative lifecycle actions.

## Prerequisites

- Java 21 JDK. Set `JAVA_HOME` to that JDK and check `./gradlew --version`.
- A running Docker-compatible engine and Docker Compose v2 or newer. Gradle uses Testcontainers for code generation and integration tests. If the engine uses a non-default socket, set `DOCKER_HOST` to the engine endpoint before running Gradle.

## Run locally

From the repository root, start PostgreSQL and wait for its health check.

```sh
docker compose --env-file gradle/postgres.env up -d --wait
docker compose --env-file gradle/postgres.env ps
export FINOPS_LOCAL_AUTH_KEY="$(openssl rand -base64 32)"
./gradlew bootRun --args='--spring.profiles.active=local'
```

From another terminal, check health. Shut down the application with Ctrl+C before stopping PostgreSQL.

```sh
curl -fsS http://localhost:8080/actuator/health
curl -fsS http://localhost:8080/actuator/health/readiness
curl -fsS http://localhost:8080/actuator/health/liveness
docker compose --env-file gradle/postgres.env down
```

Compose binds PostgreSQL to localhost and preserves data on `down`. Change `FINOPS_DB_PORT` when starting Compose if port 5432 is occupied. Set `FINOPS_DB_URL` to the matching JDBC URL when starting the application. Outside the local profile, supply `FINOPS_DB_URL`, `FINOPS_DB_USER`, and `FINOPS_DB_PASSWORD`. Set `FINOPS_DB_POOL_SIZE` to tune the HikariCP maximum. The local profile and Compose defaults use development credentials.

## Account API

Keep the same local signing key in the terminal that makes requests. The local profile listens on loopback. Python 3 is used only to mint synthetic five-minute tokens for this profile.

```sh
customer_token=$(python3 scripts/local-account-token.py customer 00000000-0000-4000-8000-000000000001)
admin_token=$(python3 scripts/local-account-token.py admin 00000000-0000-4000-8000-000000000002)
curl -i http://127.0.0.1:8080/api/v1/accounts \
  -H "Authorization: Bearer $customer_token" \
  -H 'Content-Type: application/json' --data '{"currency":"EUR"}'
curl -fsS http://127.0.0.1:8080/api/v1/accounts \
  -H "Authorization: Bearer $customer_token"
```

Use the returned `Location` and the admin token to activate the account with `POST {Location}/activate`. Admins can also block and unblock accounts. The [OpenAPI contract](docs/api/accounts.openapi.yml) covers roles, pagination and errors. Closure awaits financial checks. Outside local and test, supply `FINOPS_AUTH_ISSUER_URI` and `FINOPS_AUTH_AUDIENCE` for a trusted issuer that grants the documented scopes. Use TLS and keep the local signing key out of shared systems.

## Internal transfers

Phase 3.4 provides atomic EUR transfers between active accounts, source ownership checks, duplicate-reference protection, and participant history. The [HTTP contract](docs/api/transfers.openapi.yml) is tested with synthetic customer identities. Transfer creation requires exactly one UUID `Idempotency-Key` header and a separate UUID `reference` in the body. The test profile enables the routes. After verifying the rollout safeguards, set `FINOPS_TRANSFERS_ENABLED=true` to opt in on an existing authorized environment. The local profile remains loopback-only.

```sh
./gradlew test --tests '*Transfer*Test' --tests '*AccountApiIntegrationTest'
```

See the [transfer walkthrough, exercises, and knowledge check](docs/learning/phase-03.4-internal-transfers.md).

## Develop with OpenSpec

Use the [OpenSpec workflow](docs/openspec-workflow.md) to propose and review new changes in Codex. Start with `$openspec-explore` or `$openspec-propose`. The current milestone and next change are in the [progress record](docs/implementation-progress.md). Significant changes need explicit design approval before implementation and human review before archive.

## Verify

```sh
./gradlew ktlintCheck
./gradlew detekt
./gradlew test
./gradlew test --tests com.finops.ArchitectureTest
./gradlew generateJooq --rerun-tasks
./gradlew clean build
```

Use `./gradlew ktlintFormat` to apply Kotlin formatting. Generated Java is written to `build/generated/sources/jooq/main` and compiled by the build. Code generation and tests use disposable PostgreSQL instances. They can run while the Compose database is stopped.

Delegate IDE builds and tests to Gradle so the generator and test image configuration run through the same task graph.

See the [account walkthrough and exercises](docs/learning/phase-02-account.md), [foundation walkthrough and exercises](docs/learning/phase-01-foundation.md), [architecture](docs/architecture.md), [roadmap](docs/roadmap.md), and [verification record](docs/implementation-progress.md).

## Developer entry points

Install Java 21, Make, Docker with Compose, and OpenSSL. Run `make setup` then `make dev`. Setup creates an owner-only `.env.local` and preserves the signing key and settings on rerun. In a separate shell, run `source .env.local` before [minting a synthetic JWT](scripts/local-account-token.py). The local endpoint is `http://127.0.0.1:8080`. Use `make infra-down` to stop Compose PostgreSQL while keeping its volume.

| Task | Command |
| --- | --- |
| Check local prerequisites | `make doctor` |
| Manage Compose PostgreSQL | `make infra-up`, `make infra-status`, `make infra-down` |
| Build, run tests, or run quality and tests | `make build`, `make test`, `make check` |
| Start the optional Kind environment | `make k8s-up` |
| Run individual Kind steps | `make cluster-up`, `make image-build`, `make image-load`, `make deploy` |
| Inspect or access FinOps on Kind | `make status`, `make logs`, `make port-forward` |
| Install the Kind resource metrics service | `make metrics-up` |
| Run the disruptive Kind acceptance workflow | `make k8s-verify` |
| Remove FinOps while keeping infrastructure and data | `make undeploy` |
| Delete the named Kind cluster and its storage | `make cluster-down` |

Kind also requires Kind, kubectl, Helm 3, Python 3.8 or later, curl, shasum, and room in Docker for the control plane, two JVMs, PostgreSQL and Kafka. Use `KIND_CLUSTER=finops` and `KIND_NAMESPACE=finops` (defaults), or pass the same alternative names to every command. Kind commands obtain a dedicated kubeconfig from the named cluster. The default image tag derives from the host-built JAR and its runtime Dockerfile. Use `make port-forward` to reach `http://127.0.0.1:8080` and set `KIND_HTTP_PORT` when needed. Mint tokens with the shared Kind key in a shell with access to that namespace.

```sh
export FINOPS_LOCAL_AUTH_KEY="$(kubectl --kubeconfig .finops-kind/finops/kubeconfig \
  --context kind-finops --namespace finops get secret finops-kind-auth -o jsonpath='{.data.key}' | base64 -d)"
python3 scripts/local-account-token.py customer 8d7cb701-301b-455a-bd74-de92c9f8c13a
unset FINOPS_LOCAL_AUTH_KEY
```

Use a dedicated Kind environment for verification. The acceptance command interrupts PostgreSQL and Kafka, rolls and scales FinOps, then uninstalls and reinstalls the app. It creates persistent synthetic fixture data. The Kind PostgreSQL and Kafka services each have one instance. See migration compatibility, rollback instructions, and observed results in the [Phase 7.1 runbook](docs/phases/7.1.md#operation).
