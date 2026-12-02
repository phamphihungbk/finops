# Kotlin coding guidelines

## Cash App Misk evidence

Inspected the public repository at revision [baf4eff96a9ff0d1d8c82bda1c6ab0df7f217bdc](https://github.com/cashapp/misk/commit/baf4eff96a9ff0d1d8c82bda1c6ab0df7f217bdc). The observations come from these files at that revision.

| Source path | Observation |
| --- | --- |
| [`.editorconfig`](https://github.com/cashapp/misk/blob/baf4eff96a9ff0d1d8c82bda1c6ab0df7f217bdc/.editorconfig) | Two-space Kotlin indentation, 120-character line length, trailing commas enabled, and high thresholds for wildcard imports. |
| [`misk-backoff/src/main/kotlin/misk/backoff/ExponentialBackoff.kt`](https://github.com/cashapp/misk/blob/baf4eff96a9ff0d1d8c82bda1c6ab0df7f217bdc/misk-backoff/src/main/kotlin/misk/backoff/ExponentialBackoff.kt) | Descriptive type names match files. Constructor dependencies use private properties. Mutable retry state and helpers are private. The Backoff interface captures an interchangeable strategy. |
| [`misk-jooq/src/main/kotlin/misk/jooq/transacter/RealTransacter.kt`](https://github.com/cashapp/misk/blob/baf4eff96a9ff0d1d8c82bda1c6ab0df7f217bdc/misk-jooq/src/main/kotlin/misk/jooq/transacter/RealTransacter.kt) | A capability subpackage groups transaction abstractions. The implementation uses Kotlin `internal`, private state, and an expression body for simple delegation. |
| [`samples/exemplar/src/main/kotlin/com/squareup/exemplar/actions/HelloWebAction.kt`](https://github.com/cashapp/misk/blob/baf4eff96a9ff0d1d8c82bda1c6ab0df7f217bdc/samples/exemplar/src/main/kotlin/com/squareup/exemplar/actions/HelloWebAction.kt) | Constructor injection, nullable inputs, and a small immutable response data class next to its endpoint. |
| [`misk-backoff/src/test/kotlin/misk/backoff/ExponentialBackoffTest.kt`](https://github.com/cashapp/misk/blob/baf4eff96a9ff0d1d8c82bda1c6ab0df7f217bdc/misk-backoff/src/test/kotlin/misk/backoff/ExponentialBackoffTest.kt) | JUnit 5 tests mirror the production package and assert observable retry progression, caps, and reset. |
| [`misk-jooq/src/test/kotlin/misk/jooq/JooqTransactionContextTest.kt`](https://github.com/cashapp/misk/blob/baf4eff96a9ff0d1d8c82bda1c6ab0df7f217bdc/misk-jooq/src/test/kotlin/misk/jooq/JooqTransactionContextTest.kt) | Backtick test names describe behavior. Integration tests assert transaction participation, commits, and rollback through persisted rows. |

## FinOps conventions

- Use two spaces for Kotlin and Kotlin DSL, a 120-column target, explicit imports, final newlines, and trailing commas in multiline Kotlin lists. Configure compatible ktlint, Detekt, and EditorConfig settings in Phase 1. Use [Kotlin's official conventions](https://kotlinlang.org/docs/coding-conventions.html) for unspecified style.
- Use PascalCase for types and their files, lowerCamelCase for functions and properties, and lowercase package names. Group by business capability and colocate small related declarations. Use descriptive implementation names such as `PostgresTransferRepository`.
- Prefer immutable values and constructor injection. Use private helpers, readable expression bodies, named arguments when useful, and default arguments or top-level functions where clear. Use composition and focused interfaces at genuine boundaries. Introduce companion objects, builders, inheritance, reflection, and scope-function chains only when they solve a concrete problem.
- Prefer value classes for typed IDs and sealed interfaces for expected outcomes. Keep domain invariants safe through construction and copying. Model optional values with nullability, use exhaustive `when` expressions, and avoid unjustified non-null assertions. Check Java, Jackson, and jOOQ boundaries explicitly.
- Keep expected business rejections distinct from invalid input, infrastructure errors, and programming defects. Use typed outcomes for expected rejections and exceptions for exceptional failures. Preserve causes and test rollback.
- Use Spring MVC, Spring constructor injection, Spring transaction management, and Spring Modulith. Apply the Kotlin Spring plugin where proxying requires it. Misk framework dependencies, Guice wiring, test annotations, and transaction wrappers are outside the stack.
- Mirror source packages in tests. Use behavior names and assertions about observable state. Use real PostgreSQL for SQL and transaction behavior and explicit synchronization for concurrency tests. Prefer test doubles only where they improve clarity or allow failure injection.
