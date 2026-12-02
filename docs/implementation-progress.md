# Implementation progress

## Current phase

Phase 1 foundation is implementation-complete. Phase 2 awaits an explicit request.

| Phase | Implementation | Learning |
| --- | --- | --- |
| [0 — Planning](phases/0.md) | Complete | [Exercises and knowledge check](learning/0.md) available. Learner evidence pending. |
| [1 — Foundation](phases/1.md) | Complete | [Walkthrough, exercises, and knowledge check](learning/phase-01-foundation.md) available. Learner evidence pending. |
| 2–7 | Pending. See the [roadmap](roadmap.md). | Pending |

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
- Source builds require Docker for jOOQ generation. Detekt runs source-only rules. Modulith has no business package dependencies to exercise yet. The pure unit test layer begins with domain behavior.
- The [financial invariants](financial-invariants.md) list open accounting decisions and when to resolve them.
- Phase 0 started in an empty workspace, verified the Misk revision and six source paths, and validated the complete phase specification inventory. Phase 1 started from clean Git baseline `9e4900b`.

## Next task

Review the [Phase 2 account management specification](phases/2.md) when requested. Start with lifecycle transitions, ownership authorization, and PostgreSQL persistence tests.
