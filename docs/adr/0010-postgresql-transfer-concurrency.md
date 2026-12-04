# ADR 0010 — PostgreSQL transfer concurrency and retry

Accepted on explicit Phase 3.5 design approval. See the [OpenSpec design](../../openspec/changes/archive/2026-12-02-phase-3-5-database-concurrency/design.md) and its [financial concurrency delta](../../openspec/changes/archive/2026-12-02-phase-3-5-database-concurrency/specs/financial-concurrency/spec.md).

## Lock order

Keep Read Committed. Account lifecycle locks a customer Account row. Funding locks the customer Account row before claiming its journal and sealing. Transfers lock the Account pair in PostgreSQL UUID order, recheck eligibility and ownership, then claim the actor and business reference. Ledger locks the two customer projections in ledger UUID order and validates availability before sealing. V4 also acquires projection locks in ledger UUID order for every journal it applies. This protocol requires every writer to acquire Account locks before balance locks. The projection trigger is the sole ordinary balance writer. Applied migrations and grants retain their behavior.

Optimistic updates can detect stale balances and require a decision about conflict recovery. Conditional updates can guard a single counter but would add a second writer to the projection. Repeatable Read and Serializable can reject conflicting writes and require their own recovery strategy. The disposable comparison exercises these paths on a test counter. FinOps uses ordered locks plus database constraints and applies effects through the existing journal seal. [PostgreSQL isolation](https://www.postgresql.org/docs/17/transaction-iso.html)

## Retry boundary

The intercepted Transfer entry point rejects ambient transactions. [TransferTransaction](../../src/main/kotlin/com/finops/transfer/internal/TransferTransaction.kt) runs each attempt in one programmatic Spring transaction. It records Spring's rollback completion status and evaluates retry after the template exits and the manager finishes JDBC cleanup. A recognized PostgreSQL abort SQLSTATE, `40P01` or `40001`, and confirmed rollback are both required. Startup failures, rollback failures, callbacks after commit, integrity errors, lock timeouts, and connection failures do not authorize retry. [Spring transaction template](https://github.com/spring-projects/spring-framework/blob/v6.2.19/spring-tx/src/main/java/org/springframework/transaction/support/TransactionTemplate.java) · [PostgreSQL failure handling](https://www.postgresql.org/docs/17/mvcc-serialization-failure-handling.html)

Up to three attempts reuse the original actor, command, and business reference. Each acquires locks and evaluates current eligibility and funds again. Jittered waits outside transactions add at most 25 ms and 50 ms respectively. Interruption preserves the interrupt flag and terminates the retry with the database failure as the primary exception. The limit bounds retry count and added backoff. Database waits still determine overall execution time. Exhaustion retains the test adapter's sanitized `503` status and problem type. Uncertain commit failures do not establish that the transaction rolled back. Request replay and HTTP activation remain Phase 3.6 work.

## Evidence

[Retry integration tests](../../src/test/kotlin/com/finops/transfer/TransferRetryIntegrationTest.kt) cover a real two-session deadlock, both retry boundaries, committed-state revalidation, reference contention, exhaustion, and excluded failures. Before the next attempt starts, an independent PostgreSQL session observes the previous transaction status and committed rows. The test thread verifies the JDBC resource has cleared. Distinct transaction IDs establish separate attempts even if the pool returns the same connection. The [implementation progress record](../implementation-progress.md#phase-35-verification) records observed checks.

## Phase 3.6 follow-up

[ADR 0011](0011-transfer-idempotent-replay.md) adds client replay, separate request-key conflicts, and explicit route activation. The rollback boundary and retry budget still apply.

## Related decision

[ADR 0022](0022-risk-assessment.md) records how shared risk admission extends first authorization for transfers and payment reservations.
