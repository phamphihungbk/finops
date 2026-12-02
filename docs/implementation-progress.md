# Implementation progress

## Current phase

Phase 2 account management is implementation-complete. Phase 3.1 awaits an explicit request.

| Phase | Implementation | Learning |
| --- | --- | --- |
| [0 — Planning](phases/0.md) | Complete | [Exercises and knowledge check](learning/0.md) available. Learner evidence pending. |
| [1 — Foundation](phases/1.md) | Complete | [Walkthrough, exercises, and knowledge check](learning/phase-01-foundation.md) available. Learner evidence pending. |
| [2 — Account management](phases/2.md) | Complete. Closure deferred. | [Walkthrough, exercises, and knowledge check](learning/phase-02-account.md) available. Learner evidence pending. |
| 3–7 | Pending. See the [roadmap](roadmap.md). | Pending |

## Phase 2 verification

Verified on macOS ARM64 with Corretto 21 and OrbStack. The account feature started from clean foundation commit `9b5dd98`.

| Check | Observed result |
| --- | --- |
| `./gradlew --no-daemon clean build` | Successful. Compiled Java and Kotlin, regenerated jOOQ sources from Flyway V1 and V2, ran ktlint and Detekt, and built the executable JAR. |
| JUnit test reports | 18 passed with no skips. The suite includes three domain tests, five account PostgreSQL persistence and service tests, six real-HTTP API and bearer security tests, three foundation integration tests, and one Modulith test. |
| PostgreSQL concurrency and rollback | The second activation waited on the first transaction's actual PostgreSQL row lock. After the first commit it re-read the state and returned a conflict outcome. The rollback test verified persisted state remained unchanged. |
| jOOQ reproducibility | `diff -ru` found identical generated Java in two clean outputs, including account table and record classes. |
| Compose and packaged JAR smoke | V1 and V2 both recorded success. Confirmed health, create, listing, owner and cross-owner retrieval, admin activation, blocking and unblocking, conflict response, and disabled closure with synthetic JWTs. |
| OpenAPI and documentation | Parsed the OpenAPI YAML, resolved its local references, and checked all six operations, six exercises, and fourteen knowledge questions. |

## Phase 1 verification

Verified on macOS ARM64 with Corretto 21.0.13.1 and OrbStack Docker 29.8.2. The host default JDK was Java 23. The verification used a temporary Java 21 JDK and the OrbStack socket.

| Check | Observed result |
| --- | --- |
| `./gradlew --version` and wrapper checksums | Gradle 8.12.1 launched on Java 21. The wrapper JAR and download checksums match Gradle's published values. |
| `./gradlew --no-daemon clean build` | Successful. Java and Kotlin compiled, ktlint and Detekt passed, and the executable JAR built. |
| Gradle JUnit report | Four tests passed without skips. The Modulith architecture test passed. Three PostgreSQL integration tests verified Flyway V1, Spring's shared jOOQ/JDBC transaction connection, and Actuator health. |
| `javap -v` on Kotlin bootstrap and generated Java | JVM class file major version 65 for both languages. The Kotlin Spring configuration class is open for subclassing. |
| `diff -ru` on jOOQ output from two clean builds | Identical output. Generated `DefaultCatalog.java` and `Finops.java`. Flyway history was excluded. |
| Compose and packaged JAR smoke test | PostgreSQL became healthy. Flyway applied V1. Health, readiness, and liveness returned HTTP 200. Stopping PostgreSQL gave readiness HTTP 503 with liveness still HTTP 200. Restart restored readiness. Termination logged graceful shutdown. |
| Workflow and configuration YAML parsing | Passed locally. GitHub-hosted CI execution is pending. |

## Decisions and known limitations

- [ADR 0001](adr/0001-modular-monolith.md) chooses one application and verified business modules.
- [ADR 0002](adr/0002-money-and-ledger.md) records checked minor units and an authoritative journal.
- [ADR 0003](adr/0003-transaction-and-delivery-boundaries.md) defines local transaction and external delivery boundaries.
- [ADR 0004](adr/0004-foundation-build-and-schema-generation.md) records the Java 21 stack, Spring Boot support trade-off, digest-pinned PostgreSQL, and isolated generation from Flyway migrations.
- Source builds require Docker for jOOQ generation. Detekt runs source-only rules. Modulith now validates the first business module and checks visibility of its API and adapters.
- [ADR 0005](adr/0005-account-lifecycle-and-access.md) records the account lifecycle, locking, synthetic identity model, and closure prerequisites. Live issuer verification, durable admin auditing, and GitHub-hosted CI are outside the observed verification. Offset pagination can shift under concurrent inserts.
- The [financial invariants](financial-invariants.md) list open accounting decisions and when to resolve them.
- Phase 0 started in an empty workspace, verified the Misk revision and six source paths, and validated the complete phase specification inventory. Phase 1 started from clean Git baseline `9e4900b`.

## Next task

Review [Phase 3.1 — Money and currency](phases/3.1.md) when requested. Resolve monetary amount ranges, scale, and overflow policy before implementing arithmetic.
