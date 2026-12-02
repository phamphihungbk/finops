# ADR 0004 — Foundation stack and schema generation

Status: Accepted for Phase 1.

## Stack

Use Java 21, Spring Boot 3.5.16, and Spring Modulith 1.4.14. Spring Boot 3.5 supplies JUnit Jupiter 5.12.2 as requested. Spring Framework 7's SpringExtension requires JUnit Jupiter 6, so switching to Spring Boot 4 is a coordinated test-stack upgrade. Spring Boot 3.5.16 is the last 3.5 release in OSS support. Revisit the baseline before production use or when the JUnit constraint changes. The selected Spring Modulith train targets Boot 3.5. [Boot 3.5 release](https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/) · [SpringExtension requirements](https://docs.spring.io/spring/reference/7.0/testing/testcontext-framework/support-classes.html) · [Spring Modulith matrix](https://docs.spring.io/spring-modulith/reference/appendix.html#spring-boot-compatibility)

Use Gradle 8.12.1, Kotlin 2.1.21, and Kotlin Spring 2.1.21. Gradle 8.12.1 is within the Boot and Kotlin supported ranges and is the version Detekt 1.23.8 was built against. The Boot BOM manages the runtime database and test libraries, and the Kotlin BOM aligns the application Kotlin libraries to the compiler version. Detekt runs its standard source-only task with its bundled parser, independently of the Kotlin project compiler. [Boot system requirements](https://docs.spring.io/spring-boot/3.5/system-requirements.html) · [Kotlin Gradle compatibility](https://kotlinlang.org/docs/gradle-configure-project.html) · [Detekt compatibility](https://detekt.dev/docs/introduction/compatibility/)

## Schema and generation

Flyway owns the PostgreSQL schema. A small build-only Java entry point starts a Testcontainers PostgreSQL instance, applies the checked-in migrations, and runs jOOQ against PostgreSQL metadata. An isolated Gradle source set keeps generator dependencies out of the application bundle. The Boot BOM aligns jOOQ generator and runtime versions.

Runtime, tests, and generation use the `finops` schema. Flyway creates the schema automatically and tracks its migrations there. The first migration assigns the schema description. jOOQ excludes the history table, generates the schema class even when the schema has no business tables, and suppresses generated annotation timestamps. Tests refer to that generated class and verify the schema description on the migrated database.

Generating from an already running developer database would make the output depend on local state. Parsing migration DDL directly would rely on a separate interpretation of PostgreSQL SQL. Generating from an isolated migrated server costs Docker startup time and exercises the server's actual DDL behavior. Compose, tests, and generation use a shared multi-platform image digest.

Generate sources during the build and keep them under `build/`. This prevents committed generated code from drifting and keeps migration diffs focused. Gradle can reuse up-to-date output. Clean source builds require a running Docker engine. Code generation has its own Java classpath and participates in the Java 21 toolchain. [jOOQ generator configuration](https://www.jooq.org/doc/latest/manual/code-generation/codegen-configuration/)
