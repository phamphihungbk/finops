# Phase 4.1 — Transactional Outbox

**Learning status** — Pending learner evidence.

## Objectives

- Trace a business event through two Kotlin modules on one Spring-bound JDBC connection.
- Explain how PostgreSQL checks event presence and identity at commit.
- Reason about concurrency, lease deadlines, and ambiguous worker acknowledgments.

## Walkthrough

1. [TransferService](../../src/main/kotlin/com/finops/transfer/TransferService.kt) creates an event ID on the new-write branch. The transfer repository persists the ID and replay snapshot. Ledger seals the journal and applies its projections. [OutboxAppender](../../src/main/kotlin/com/finops/outbox/OutboxAppender.kt) uses `MANDATORY` propagation, so it participates in the existing transaction. Spring interception and the thread-bound JDBC connection matter because a separate transaction could commit only one side of the change.
2. [V8](../../src/main/resources/db/migration/V8__transactional_outbox.sql) uses two deferred foreign keys. A new transfer references its expected event. The event references the transfer, expected ID, and completion instant together. Older rows retain a null expected ID. A separate insert guard enforces the new requirement without rewriting historical transfers.
3. [OutboxWorker](../../src/main/kotlin/com/finops/outbox/internal/OutboxWorker.kt) rejects ambient transactions and owns one Read Committed transaction per operation. PostgreSQL skips rows locked by competing claims, then stamps deadlines and distinct lease tokens. Each call returns after its transaction commits. Phase 4.1 drives these calls through test workers.
4. Acknowledgment locks the row, samples database wall time, and compares the current token and deadline. At equality the lease is expired. A newer token fences an older worker even if it successfully sent the event. The [runtime grants](../../scripts/grant-outbox-runtime.sql) allow checked transitions through functions while limiting producer writes to the event fields.

## Exercises

| Exercise | Instructions | Expected observation | Investigate |
| --- | --- | --- | --- |
| Observe the shared commit | In the [recording suite](../../src/test/kotlin/com/finops/outbox/OutboxRecordingIntegrationTest.kt), place breakpoints after append and after the call returns. Compare the writer's rows with a separate session. | The independent observer sees the financial write and event together after commit. | Which rows can the writer see earlier? |
| Compare the reciprocal constraints | In a disposable PostgreSQL fixture, remove one relation check locally and attempt both a missing event and a mismatched event. Restore the migration before other checks. | With one constraint removed, the two invalid writes fail differently. | Which failures does each direction catch? Why does the expected ID also need uniqueness? |
| Inspect claim contention | Run [OutboxWorkerIntegrationTest](../../src/test/kotlin/com/finops/outbox/OutboxWorkerIntegrationTest.kt). Inspect PostgreSQL lock observations while two sessions compete for a batch. | The competing sessions receive disjoint batches. | Which rows can the second worker claim? Can its acknowledgment finish first? |
| Explore the deadline | Change the lease predicate locally to allow equality, then run the worker suite. Inspect the blocking acknowledgment that crosses expiry. | The equality test detects the changed boundary. | Which comparisons require database time after taking the lock? |
| Reproduce an ambiguous acknowledgment | In the worker suite, acknowledge a valid lease and discard the returned result, then repeat. Contrast it with a commit failure injected by the test. | The first run retains the publication timestamp. The commit failure preserves the lease. | Can the caller distinguish the two from the second response alone? |

## Interview questions

1. Why does the application append require an existing transaction while the worker operations reject one?
2. Which partial effects could commit if event recording used a different connection?
3. How do the reciprocal keys distinguish a pre-cutover transfer from a new one with an old timestamp?
4. Why keep both the event ID and the claim token?
5. What can change between the start of acknowledgment and acquisition of the row lock?
6. Where is the duplicate-delivery window when a later publisher talks to Kafka?
7. Why does claim order carry no delivery-order guarantee?
8. When would retention need its own durable record of the one-event guarantee?

## Further reading

See [ADR 0003](../adr/0003-transaction-and-delivery-boundaries.md), [ADR 0013](../adr/0013-transactional-outbox.md), and the [phase evidence](../phases/4.1.md#acceptance-evidence-map).
