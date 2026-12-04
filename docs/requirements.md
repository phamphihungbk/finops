# Requirements

FinOps models banking operations using synthetic customers and money. The project aims for financial correctness, maintainability, reliability, and demonstrable Kotlin/JVM and Spring proficiency.

## Functional requirements

| ID | Capability | Required behavior |
| --- | --- | --- |
| FR-01 | Accounts | Create and retrieve accounts with an owner, one currency, and explicit lifecycle rules. Validate ownership and eligibility for each operation. |
| FR-02 | Ledger | Record balanced, immutable journal entries and debit and credit postings. Establish opening funds through a journal entry. Report booked and available balances. |
| FR-03 | Transfers | Transfer funds between eligible same-currency accounts atomically. Provide status and paginated history. Phase 3.4 provides completed transfers and participant history in the test profile. Phase 3.6 adds authorized replay of committed successes and explicit HTTP activation. Auditable reversals follow in Phase 3.7. |
| FR-04 | Payments | Use a simulated provider with stable provider idempotency keys, explicit timeouts, status queries, and a recoverable state machine. Reserve, release, settle, and reverse funds under explicit rules. |
| FR-05 | Events | Persist outbox events with financial state. Deliver them through Kafka with retries, crash recovery, ordering rules, and consumer deduplication. |
| FR-06 | Reconciliation | Match internal and simulated provider records. Report missing, duplicate, amount, and status mismatches. Reprocess safely. |
| FR-07 | Risk | Enforce per-transaction and daily limits under concurrency and combine them with account eligibility and simulated risk results. |
| FR-08 | Notifications | Consume financial events and persist simulated notifications. Handle duplicates and retryable failures. |

## API and security

- Use Spring MVC and resource-oriented HTTP APIs. Publish OpenAPI with validation, stable error shapes, status codes, idempotency headers for money-moving writes, and deterministic pagination.
- Use ISO 8601 timestamps in API contracts and persist instants in UTC. Serialize amount and currency explicitly. Map persistence records to external DTOs.
- Authenticate callers and authorize resources by owner or explicit operational role. Restrict funding, recovery, reconciliation, and reversal operations to authorized actors. Audit access and mutations where applicable. Keep tokens, secrets, and sensitive identifiers out of logs and metric labels.
- Publish transaction APIs only once ownership, validation, atomic posting, concurrency safety, and idempotency are verified. Earlier internal slices can be exercised through tests.

## Reliability and engineering

- Keep authoritative financial records in PostgreSQL. Use Flyway, jOOQ, HikariCP, and synchronous JDBC inside transactions. Verify important schema rules and query plans.
- Use structured logging, correlation, health, readiness, liveness, Micrometer, Prometheus, Grafana, and OpenTelemetry as phases require. Track outcomes, provider latency, pool usage, consumer lag, outbox backlog and failures, reconciliation mismatches, retries, and deadlocks.
- Run behavior tests with JUnit 5. Use test doubles where a real collaborator adds no value. Use Kotest for properties and Testcontainers for integration semantics. Coordinate concurrency tests with synchronization primitives. Enforce module boundaries with Spring Modulith.
- Use Docker Compose locally, GitHub Actions for checks, and k6, JFR, JDK diagnostics, and supported async-profiler for reproducible experiments. Performance results include workload, environment, throughput, and P50/P95/P99 latencies.

## Scope limits

Real funds, live providers, regulatory certification, cryptocurrency, FX trading, lending, credit scoring, complex fraud detection, user interfaces, and microservices are outside project scope. Phase 7.1 permits Kubernetes as an optional local development and multi-instance verification environment. The Gradle and Docker Compose workflow remains available.

## Phase 2 account rules

Customers create pending EUR accounts and retrieve or page through their own accounts. Only administrators can activate a pending account, block an active account, or unblock a blocked account. Active accounts pass the account-status portion of eligibility. Closure requires authoritative evidence of zero booked balance, zero reservations, no unresolved payments, and no outstanding obligations.

## Phase 3.2 ledger rules

A trusted synthetic funding command posts a balanced EUR journal for an active account. It reuses the customer's single liability ledger account. PostgreSQL prevents duplicate source references, unbalanced commits, and ordinary writes to sealed history. Customer accounts gain financial history through journal postings. Phase 3.3 implemented booked balance projections. Phase 3.4 delivered the transfer contract in the test profile. Transfer HTTP activation follows the roadmap gates.
