# FinOps

FinOps is a simulated banking backend and a hands-on Kotlin/JVM and Spring learning project. Phase 1 provides the application, PostgreSQL, and build foundation.

## Prerequisites

- Java 21 JDK. Set `JAVA_HOME` to that JDK and check `./gradlew --version`.
- A running Docker-compatible engine and Docker Compose v2 or newer. Gradle uses Testcontainers for code generation and integration tests. If the engine uses a non-default socket, set `DOCKER_HOST` to the engine endpoint before running Gradle.

## Run locally

From the repository root, start PostgreSQL and wait for its health check.

```sh
docker compose --env-file gradle/postgres.env up -d --wait
docker compose --env-file gradle/postgres.env ps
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

See the [foundation walkthrough and exercises](docs/learning/phase-01-foundation.md), [architecture](docs/architecture.md), [roadmap](docs/roadmap.md), and [verification record](docs/implementation-progress.md).
