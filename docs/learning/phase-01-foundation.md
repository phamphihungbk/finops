# Phase 1 — Kotlin and Spring Boot foundation

## Learning objectives

Trace a Gradle task graph through Kotlin compilation and Java bytecode. Explain Spring bean creation, subclass proxies, and auto-configuration. Follow a JDBC connection through HikariCP, Flyway, and jOOQ. Understand how Testcontainers and Spring Modulith verify different application boundaries.

## Selected versions

| Component | Version |
| --- | --- |
| JDK and bytecode | 21 |
| Gradle Wrapper | 8.12.1 |
| Kotlin JVM, Spring plugin, and BOM | 2.1.21 |
| Spring Boot, MVC, and Actuator starters | 3.5.16 |
| Spring Modulith Core | 1.4.14 |
| PostgreSQL image / JDBC driver | 17.12 Alpine, digest pinned / 42.7.11 |
| jOOQ generator and runtime | 3.19.35 |
| Flyway | 11.7.2 |
| HikariCP | 6.3.3 |
| Jackson Kotlin | 2.21.4 |
| JUnit Jupiter / Testcontainers | 5.12.2 / 1.21.4 |
| ktlint / Gradle plugin / Detekt | 1.7.1 / 13.1.0 / 1.23.8 |

The [version catalog](../../gradle/libs.versions.toml) pins tools and BOMs. The [Boot BOM](https://docs.spring.io/spring-boot/3.5/appendix/dependency-versions/coordinates.html) supplies the database and test versions. The [stack ADR](../adr/0004-foundation-build-and-schema-generation.md) covers compatibility and support. [PostgreSQL 17.12 release](https://www.postgresql.org/docs/17/release-17-12.html)

## Guided walkthrough

### Gradle, Kotlin, and the JVM

[The build script](../../build.gradle.kts) declares tasks and dependencies. Gradle initialization reads the project settings. Configuration evaluates the script and wires task providers. Execution runs the selected graph. The generator is a JavaExec task, so configuration does not start PostgreSQL. `compileKotlin` depends on generation because Kotlin resolves Java symbols before `compileJava` emits their bytecode.

Gradle resolves plugin artifacts separately from project dependencies. A version catalog provides aliases. BOMs provide dependency constraints. Use `dependencyInsight` to see why a version won. The Kotlin version shown by `./gradlew --version` belongs to Gradle's Kotlin DSL. The catalog pins the compiler for application code. The Java toolchain chooses the Java 21 compiler and launchers for tasks. The Kotlin JVM target tells the Kotlin compiler to emit Java 21 class files. Kotlin's Java interoperability lets the Kotlin test call the generated Java schema directly. Strict JSR-305 handling honors applicable Java nullability metadata, while unannotated Java APIs can still surface platform types. Unlike PHP or Node.js runtime execution, this build validates types and JVM targets before running application code.

### Spring startup and proxies

[FinOpsApplication.kt](../../src/main/kotlin/com/finops/FinOpsApplication.kt) calls `runApplication`. `@SpringBootApplication` supplies configuration, scans from `com.finops`, and enables conditional auto-configuration. The bean factory reads definitions, resolves constructor dependencies, and applies post-processors. Spring binds environment values into its typed property objects from [application.yml](../../src/main/resources/application.yml) and the [local profile](../../src/main/resources/application-local.yml). Boot starts Tomcat and registers Actuator health. Graceful shutdown drains in-flight web work within the configured shutdown window.

Kotlin emits final classes and members by default. A subclass proxy needs to override intercepted methods. The Kotlin Spring plugin opens classes and members covered by recognized Spring annotations and meta-annotations. For example, `@SpringBootApplication` leads to a Spring configuration stereotype. Interface-based proxies remain an option for interface contracts. Calls within the target object bypass the proxy. The transaction integration test uses `TransactionTemplate`, which makes the boundary explicit.

### PostgreSQL, Flyway, and jOOQ

[Compose](../../compose.yml) runs PostgreSQL on loopback. Auto-configuration picks HikariCP from the JDBC starter pulled in by the jOOQ starter. A DataSource supplies JDBC connections. The Hikari pool lends a logical connection and returns the underlying physical connection to the pool on close. A Spring transaction pins a connection for its scope. The configured acquisition timeout bounds waiting for a pool slot or a usable connection.

Flyway connects at startup, creates the schema if needed, checks migration history and checksums, and applies pending migrations. [V1](../../src/main/resources/db/migration/V1__describe_finops_schema.sql) assigns a schema comment. Boot configures jOOQ's DSLContext around Spring's transaction-aware JDBC integration. The [integration test](../../src/test/kotlin/com/finops/FoundationIntegrationTest.kt) verifies that jOOQ and JdbcTemplate see the same PostgreSQL backend PID inside one Spring transaction.

[jOOQ generation](../../src/jooqCodegen/java/com/finops/build/JooqCodegen.java) applies the same SQL to a disposable server and uses its catalog as input. jOOQ references generated tables, fields, records, and types in a SQL DSL and executes through JDBC. JPA/Hibernate center on mapped entities, persistence contexts, and dirty checking. Explicit SQL makes conditional updates, lock clauses, row counts, and execution plans visible in the financial write path. This phase only generates a schema and catalog.

### Test layers and quality gates

[FoundationIntegrationTest](../../src/test/kotlin/com/finops/FoundationIntegrationTest.kt) uses a real MVC server on a random port and a Spring-managed PostgreSQL container. `@ServiceConnection` supplies connection details for JDBC and Flyway. Spring starts the container before dependent beans and stops it when closing the context. TestContext caches compatible contexts in one test JVM. The integration tests exercise startup, migration validation, PostgreSQL connectivity, transaction participation, and HTTP health. A unit test would cover a pure behavior without this infrastructure. Phase 1 has no business logic to unit-test. PostgreSQL-specific catalog behavior, SQL, and JDBC semantics require PostgreSQL.

[ArchitectureTest](../../src/test/kotlin/com/finops/ArchitectureTest.kt) verifies the package graph without a Spring context. Modulith models direct application subpackages, treats the root package of each module as its default public API, and checks cycles and access to internals. Declare named interfaces and allowed dependencies as real modules arrive. Kotlin `internal` limits callers at compilation-module scope, so another business package in the same Gradle module can still access such declarations. A static package check cannot prove data ownership, runtime wiring, or dynamic access.

Formatting rewrites layout. Linting checks source conventions. Detekt flags source patterns such as long methods. Compilation verifies types and emits bytecode. Architecture verification checks module dependencies. [EditorConfig](../../.editorconfig) uses ktlint's IntelliJ style profile to match Misk's two-space indentation, explicit imports, 120-column target, and multiline trailing commas. [Detekt](../../config/detekt/detekt.yml) keeps the default rules and sets a 40-line method threshold. Its standard source-only task avoids type resolution across different Kotlin compiler versions. Generated Java is outside Kotlin formatting and analysis. The [CI workflow](../../.github/workflows/verify.yml) runs the full Gradle build on Linux with Java 21, Docker, and Gradle caching.

## Hands-on exercises

Use the [README workflow](../../README.md) with a scratch branch for experimental code.

### 1. Inspect Kotlin bytecode

- **Objective:** Relate a top-level Kotlin function and a Spring configuration class to JVM class files.
- **Files:** [FinOpsApplication.kt](../../src/main/kotlin/com/finops/FinOpsApplication.kt), [build.gradle.kts](../../build.gradle.kts).
- **Instructions:** Run `./gradlew compileKotlin`, then `javap -v -p -classpath build/classes/kotlin/main com.finops.FinOpsApplicationKt com.finops.FinOpsApplication`.
- **Expected observations:** Separate class files represent the top-level entry point and application configuration. Inspect method flags and the class file version.
- **Investigate:** Where is the entry point emitted? How do you identify the bytecode target? What is Kotlin metadata used for?

### 2. Inspect bean creation

- **Objective:** Explain why the JDBC, Flyway, and jOOQ beans appear.
- **Files:** [Build script](../../build.gradle.kts), [application.yml](../../src/main/resources/application.yml).
- **Instructions:** Run `./gradlew bootRun --args='--spring.profiles.active=local --debug'`. Identify the matching conditions for the three database auto-configurations. Trace the resolved dependencies with `./gradlew dependencies --configuration runtimeClasspath`.
- **Expected observations:** The condition report identifies contributing classes and configured beans.
- **Investigate:** Which bean triggers jOOQ configuration? What changes if you provide a DataSource?

### 3. Inspect a Spring proxy

- **Objective:** Observe an actual subclass proxy and its target.
- **Files:** [FoundationIntegrationTest.kt](../../src/test/kotlin/com/finops/FoundationIntegrationTest.kt), [FinOpsApplication.kt](../../src/main/kotlin/com/finops/FinOpsApplication.kt).
- **Instructions:** Debug the integration test. Inspect the runtime class of the application's configuration bean from the context. Add a test-only transactional Spring bean and inspect its class name and `AopUtils` results.
- **Expected observations:** Configuration enhancement and transaction advice can produce different proxy behavior. Compare both runtime types with their source declarations.
- **Investigate:** Which instance does the caller hold? What would change with an interface proxy? Which class actually runs the method?

### 4. Experiment with finality and self-invocation

- **Objective:** Locate the subclassing and call-site constraints on proxy advice.
- **Files:** [Build script](../../build.gradle.kts), [FoundationIntegrationTest.kt](../../src/test/kotlin/com/finops/FoundationIntegrationTest.kt).
- **Instructions:** Add an isolated test-only Spring bean with a transactional method and a second method that invokes it on the same instance. Observe transaction state from both entry paths. Explicitly finalize the advised test method or remove the Kotlin Spring plugin temporarily and rerun the test.
- **Expected observations:** The outcomes depend on whether Spring can intercept the entry path and override the method.
- **Investigate:** Which change prevents subclassing? Why can a method call from the same object bypass advice? When would `TransactionTemplate` avoid that constraint?

### 5. Observe HikariCP

- **Objective:** Distinguish application concurrency from database connection capacity.
- **Files:** [application.yml](../../src/main/resources/application.yml), [FoundationIntegrationTest.kt](../../src/test/kotlin/com/finops/FoundationIntegrationTest.kt).
- **Instructions:** Start the app with `FINOPS_DB_POOL_SIZE=2 ./gradlew bootRun --args='--spring.profiles.active=local --spring.datasource.hikari.register-mbeans=true'`. Inspect `com.zaxxer.hikari` in `jconsole`. In an isolated test, hold two borrowed connections and attempt a third acquisition.
- **Expected observations:** Active, idle, and waiting counts change with borrowed connections. Waiting can hit the configured timeout.
- **Investigate:** Does closing the JDBC handle close the physical session? What changes if the first connection is closed before the timeout?

### 6. Reproduce database loss

- **Objective:** Compare readiness with liveness during a dependency outage.
- **Files:** [application.yml](../../src/main/resources/application.yml), [Compose](../../compose.yml).
- **Instructions:** Start the app. Run `docker compose --env-file gradle/postgres.env stop`. Check the readiness and liveness URLs from the README with `curl -i`. Restart PostgreSQL with `up -d --wait` and poll readiness again.
- **Expected observations:** Dependency health can change while the web process remains live. Readiness can recover after PostgreSQL returns.
- **Investigate:** Which health contributor caused the transition? How long did it take? How does this differ from database loss before startup?

### 7. Investigate Flyway migration startup

- **Objective:** Observe migration history and checksum validation.
- **Files:** [V1 migration](../../src/main/resources/db/migration/V1__describe_finops_schema.sql), [application.yml](../../src/main/resources/application.yml).
- **Instructions:** Compare application logs across two starts. Run `docker compose --env-file gradle/postgres.env exec postgres psql -U finops -d finops -c 'select version, description, success from finops.flyway_schema_history'`. On an isolated Compose project and scratch branch, edit the applied migration's SQL comment value and restart against that project's database.
- **Expected observations:** The history reports one successful application per version. Editing applied SQL can fail checksum validation.
- **Investigate:** What makes a database with existing history behave differently from a fresh generator container? What is the correct next versioned change?

### 8. Inspect generated jOOQ sources

- **Objective:** Connect a PostgreSQL schema change to generated types.
- **Files:** [JooqCodegen.java](../../src/jooqCodegen/java/com/finops/build/JooqCodegen.java), [build.gradle.kts](../../build.gradle.kts), [V1 migration](../../src/main/resources/db/migration/V1__describe_finops_schema.sql).
- **Instructions:** Run `./gradlew generateJooq --rerun-tasks` and inspect `build/generated/sources/jooq/main`. Add a migration with a throwaway table on the scratch branch. Regenerate and compare generated files across two forced runs for the same migration set.
- **Expected observations:** The table generates typed metadata and records. Identical migration inputs reproduce identical files.
- **Investigate:** Why is Flyway history excluded? When does the generator run again? Why would introspecting a long-lived developer database weaken this exercise?

## Knowledge check

1. How do you prove a Kotlin class and a generated Java class target Java 21? What role does the Gradle toolchain play?
2. Which parts of the Gradle build run during configuration and execution? When does a changed migration invalidate generation?
3. How do Java platform types enter Kotlin? What changes when the Java API supplies recognized nullability annotations?
4. Which Spring stereotypes cause Kotlin Spring to open classes? How do you verify the resulting modifiers?
5. How does Spring resolve constructor injection when multiple beans share a type? How does that differ from Gradle dependency resolution?
6. Why can a self-invoked transactional method run without advice? Compare subclass proxies, interface proxies, and a transaction template.
7. Which conditions produce the DataSource, Flyway, and DSLContext beans? What evidence would you inspect if one were missing?
8. How do a pool checkout, a physical JDBC connection, and a transaction-bound connection differ? What happens on pool exhaustion?
9. Compare jOOQ and JPA for a conditional balance update whose outcome depends on the number of affected rows.
10. How does Spring's context cache interact with a service-connection container bean? What happens when the test context is evicted?

## Further reading and known gaps

- [Gradle build lifecycle](https://docs.gradle.org/8.12.1/userguide/build_lifecycle.html)
- [Kotlin Spring compiler plugin](https://kotlinlang.org/docs/all-open-plugin.html#spring-support)
- [Spring Boot SQL support](https://docs.spring.io/spring-boot/3.5/reference/data/sql.html)
- [Spring Boot Testcontainers](https://docs.spring.io/spring-boot/3.5/reference/testing/testcontainers.html)
- [Spring Modulith verification](https://docs.spring.io/spring-modulith/reference/1.4/verification.html)

The module graph has no business packages yet. Code generation and integration tests require Docker. Detekt currently performs source-only analysis. Learner understanding remains unassessed. Use the exercises and knowledge check as evidence before closing the learning milestone.
