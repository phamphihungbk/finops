# FinOps agent instructions

<!-- CODEGRAPH_START -->
## CodeGraph

If the repository root contains `.codegraph/`, use `codegraph_explore` before searching or reading source to locate code and follow call paths. Use `codegraph explore` if the MCP tool is unavailable. Skip CodeGraph when the index is absent.
<!-- CODEGRAPH_END -->

## Project rules

- Build FinOps as one Kotlin/JVM application on Java 21 with Spring Boot, PostgreSQL, and business modules verified by Spring Modulith. Read [architecture](docs/architecture.md) and [coding guidelines](docs/coding-guidelines.md) before changing code.
- Deliver only the requested phase. Read [requirements](docs/requirements.md), [financial invariants](docs/financial-invariants.md), applicable ADRs, [progress](docs/implementation-progress.md), and the [phase specification](docs/roadmap.md). Explain critical financial and concurrency designs before coding. Pause at explicit approval gates. Begin Phase 1 only after explicit user approval.
- Keep PostgreSQL authoritative. Protect financial writes with explicit transaction boundaries and database enforcement. Never use floating point for money, mutate posted history, call an external service while holding financial database locks, or run parallel JDBC operations in a thread-bound Spring transaction.
- Protect sensitive APIs before exposure. Use synthetic data, environment-managed secrets, and sanitized logs. Require ownership checks on customer operations.
- Add dependencies when needed and verify compatibility. Avoid scaffolding future modules, speculative abstractions, and changes to applied Flyway migrations unless a development-only exception is documented.
- Verify with applicable build, formatting, analysis, unit, integration, architecture, and invariant checks. Use PostgreSQL and Kafka containers for relevant integration tests. Record actual results and blockers. Report measured performance only.
- Follow the [learning workflow](docs/learning/workflow.md). Update implementation and learning status independently. Leave exercise solutions to the learner unless asked.
- After each major phase, support independent review of Kotlin, Spring, financial correctness, transactions, concurrency, failures, security, boundaries, tests, and complexity. Give each finding a Critical, High, Medium, or Low severity and a source reference. Identify confirmed defects and speculative improvements explicitly.
