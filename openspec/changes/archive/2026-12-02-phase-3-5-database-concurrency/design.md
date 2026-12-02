# Phase 3.5 design

**Status** — Approved for implementation and archived following separate human approval. See [ADR 0010](../../../../docs/adr/0010-postgresql-transfer-concurrency.md).

## Context

[TransferService](../../../../src/main/kotlin/com/finops/transfer/TransferService.kt) uses a Spring transaction template at Read Committed. It locks both Account rows through the Account API, claims the actor-scoped business reference, and calls the Ledger write API in the same transaction. [LedgerTransfers](../../../../src/main/kotlin/com/finops/ledger/LedgerTransfers.kt) locks the liability projections before checking funds. Trusted funding uses one Account lock and the V4 seal. Account lifecycle changes lock the same Account rows. [ADR 0009](../../../../docs/adr/0009-internal-transfer-transaction.md) records the current transfer transaction and problem mapping.

## Goals / Non-Goals

**Goals**

- Prove a common lock order across Account lifecycle, trusted funding, and internal transfers under PostgreSQL contention.
- Recover from confirmed aborted transfer transactions with a bounded policy and support it with transaction-level evidence.
- Preserve exact minor units, authorization, immutable double-entry postings, Ledger authority, synchronous projections, and duplicate-effect protection.

**Non-goals**

Full request replay, normal-profile HTTP activation, external movements, a standalone withdrawal feature, generalized retry for all services, and new dependencies.

## Decisions

1. **Keep Read Committed and ordered row locks.** Acquire customer Account rows in PostgreSQL UUID order, before journal or balance work. Recheck status, ownership, and currency under those locks. Keep the existing actor/reference claim before provisioning and the transfer balance locks in ledger UUID order. Funding holds its customer Account row before acquiring projection locks in the V4 seal. No writer in this scope may acquire an Account lock after acquiring a projection lock. Verify the protocol across writer combinations and preserve V4 and V5 as applied migrations. See [PostgreSQL transaction isolation](https://www.postgresql.org/docs/17/transaction-iso.html).
2. **Retry outside the transfer transaction template.** Use a maximum of three attempts, including the first. Retry PostgreSQL `40P01` and `40001` when the transaction boundary has exited and PostgreSQL has reported the abort. Match SQLSTATE from the underlying exception, including wrapped commit failures. Keep the actor and business reference stable across attempts. Reacquire locks, re-read eligibility and funds, and let the database arbitrate reference collisions. Use short jittered delays up to 25 ms and 50 ms respectively between failed attempts, with no bound connection during the delay. Stop on interruption and preserve the interrupt flag. A small operation-local policy keeps the retry scope explicit. [PostgreSQL serialization failure handling](https://www.postgresql.org/docs/17/mvcc-serialization-failure-handling.html)
3. **Keep the existing failure contract.** Exhausted retryable aborts keep the test HTTP adapter's existing sanitized `503`. A `55P03` lock failure remains an immediate `503`. Expected business rejections, SQL integrity failures, and ambiguous commit or connection errors leave the retry loop immediately. PostgreSQL may have committed on an ambiguous connection failure. The caller must not be told that it rolled back. The Phase 3.6 change will address request replay and activation.
4. **Preserve the seal as projection writer.** Evaluate optimistic version checks, atomic conditional updates, and Serializable in controlled comparisons. Direct conditional projection debits would add a second writer alongside the seal. Optimistic changes need a defined conflict and reload protocol. Serializable changes which anomalies cause aborts and still needs retry. Ordered locking keeps the current schema and reuses the established trigger enforcement.
5. **Record the decision after approval.** Add a focused concurrency ADR that contextualizes [ADR 0003](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md) and [ADR 0009](../../../../docs/adr/0009-internal-transfer-transaction.md). Link the ADR and the verified capability spec during review. Update the main spec when the verified change is archived.

## Risks / Trade-offs

- Ordering prevents cycles among cooperating writers with the same protocol. Manual or future code can introduce a different order. A deterministic deadlock test should create such a cycle in a disposable database without changing the production order.
- Three attempts bound retry count and the policy bounds added backoff. PostgreSQL's configured lock and statement waits still determine overall latency. Tune operational timeouts in a later measured change.
- A retry can observe a different business result after another operation commits. A lost response or connection failure at commit needs the later replay contract.
- Verification will compare committed rows and reconstruct projection sums independently. Use barriers and PostgreSQL lock observations. Use a single-attempt injected failure to cover deterministic rollback and a real two-session cycle to prove actual deadlock handling. Inject serialization aborts where needed to exercise translation without changing the production isolation level.

## Learning preview

Trace row locks, thread-bound JDBC, the Spring transaction proxy and template boundary, rollback, and retries across tests and source. Compare Read Committed, Repeatable Read, and Serializable through an isolated lost-update or write-skew exercise. The implementation learning guide should include a Kotlin walkthrough of typed outcomes and exception classification, PostgreSQL and accounting exercises, and unanswered interview questions. Learner evidence remains pending.
