# FinOps agent instructions

<!-- CODEGRAPH_START -->
## CodeGraph

If the repository root contains `.codegraph/`, use `codegraph_explore` before searching or reading source to locate code and follow call paths. Use `codegraph explore` if the MCP tool is unavailable. Skip CodeGraph when the index is absent.
<!-- CODEGRAPH_END -->

## Project rules

- Build FinOps as one Kotlin/JVM application on Java 21 with Spring Boot, PostgreSQL, and business modules verified by Spring Modulith. Read [architecture](docs/architecture.md) and [coding guidelines](docs/coding-guidelines.md) before changing code.
- Deliver only the requested phase or explicitly approved independent change. Read [requirements](docs/requirements.md), [financial invariants](docs/financial-invariants.md), applicable ADRs, [progress](docs/implementation-progress.md), and the [roadmap](docs/roadmap.md). For roadmap work, read the linked phase specification. Use the [OpenSpec workflow](docs/openspec-workflow.md) for new changes.
- Keep PostgreSQL authoritative. Protect financial writes with explicit transaction boundaries and database enforcement. Never use floating point for money, mutate posted history, call an external service while holding financial database locks, or run parallel JDBC operations in a thread-bound Spring transaction.
- Protect sensitive APIs before exposure. Use synthetic data, environment-managed secrets, and sanitized logs. Require ownership checks on customer operations.
- Add dependencies when needed and verify compatibility. Avoid scaffolding future modules, speculative abstractions, and changes to applied Flyway migrations unless a development-only exception is documented.
- Verify with applicable build, formatting, analysis, unit, integration, architecture, and invariant checks. Use PostgreSQL and Kafka containers for relevant integration tests. Record actual results and blockers. Report measured performance only.
- Follow the [learning workflow](docs/learning/workflow.md). Update implementation and learning status independently. Leave exercise solutions to the learner unless asked.
- After each major phase, support independent review of Kotlin, Spring, financial correctness, transactions, concurrency, failures, security, boundaries, tests, and complexity. Give each finding a Critical, High, Medium, or Low severity and a source reference. Identify confirmed defects and speculative improvements explicitly.


## Architecture documentation

- Assess architecture documentation impact for every change. In the proposal, name affected documents, sections, and diagrams and cite their evidence sources. Record a specific reason when no update is needed.
- Add explicit documentation and diagram tasks for changes affecting architecture or business workflows. Update only the affected sections and diagrams and preserve unrelated documentation. See the [architecture documentation review](docs/openspec-workflow.md#architecture-documentation-review).
- Before archiving, compare changed documentation and diagrams with the final code, configuration, migrations, and tests. Record the evidence, Mermaid rendering and local link checks, and any limits in the change. Review the no-update reason against the final implementation when applicable.

## OpenSpec approval gates

- Explore, propose, specify, design, and plan tasks before implementation. Phase 1 retains its explicit approval requirement.
- Obtain explicit human approval of the named change and its design before implementation when it affects financial invariants, Ledger behavior, balance management, transaction boundaries, database concurrency, idempotency, payment state machines, security, or module architecture. Reopen review after a material design change. A request to plan, completed artifacts, or passing validation does not record approval.
- Verify implementation against each acceptance scenario and present evidence and limitations. Obtain explicit human review and approval before syncing main specs or archiving a significant change. Keep implementation and learning status independent.
