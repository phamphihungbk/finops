# ADR 0013 — Transactional outbox and leased claims

The user approved the [Phase 4.1 design](../../openspec/changes/archive/2026-12-03-phase-4-1-transactional-outbox/design.md) for implementation on 2026-12-03 and separately approved archive on 2026-12-03. [ADR 0003](0003-transaction-and-delivery-boundaries.md) establishes the financial commit and external delivery boundary.

## Event and financial commit

Transfer constructs one immutable TransferCompleted v1 event on the new-write branch. Its fields are the event ID, event type, schema version, transfer ID, and occurrence instant. Occurrence equals the transfer's stored completion time. Recording time, transaction identity, and lease state are database metadata. Amount, currency, customer identity, account IDs, business reference, and request key are outside v1.

Transfer stores the event UUID with the provisional transfer and replay result, calls Ledger, then uses the transaction-required Outbox append API. All writes use the same Spring-bound JDBC connection. Ledger still owns sealed postings and projected balances. The existing lock order and confirmed-abort retry policy apply. Rejections, replays, funding, and reversals do not append events.

[V8](../../src/main/resources/db/migration/V8__transactional_outbox.sql) requires an expected UUID for every new transfer. Deferred foreign keys enforce presence and match the event to the transfer's ID, unique expected UUID, and completion instant. A zero-event commit, orphan, duplicate, or timestamp mismatch fails even for permitted SQL writers. Existing transfers have a null expected ID and cannot acquire an event later. Backdated new writes still require an event.

## Worker transaction and authorization

Claim and acknowledgment each own a short Read Committed transaction and return after commit. PostgreSQL uses `FOR NO KEY UPDATE SKIP LOCKED` to select a bounded batch ordered by recording time and event ID. A claim accepts 1–100 rows and a 1-second to 5-minute lease. A database-stamped insertion transaction ID excludes the transaction's own uncommitted events. An expired event is directly reclaimable with the same event ID and a fresh token.

Acknowledgment samples database wall time after locking the event. A matching token and a deadline strictly in the future are required. Success records the publication instant and clears the lease. Expired, stale, and repeated acknowledgments return `NOT_CURRENT_CLAIM` without changes. Acknowledged rows are retained and cannot be claimed. Recording order is a selection preference. Concurrent workers and reclaim can change delivery order.

The restricted runtime role can insert only the immutable event fields. The [runtime grants](../../scripts/grant-outbox-runtime.sql) expose guarded worker functions and deny direct metadata updates, deletion, and truncation. Migration ownership is separate. This phase exercises the worker through explicit PostgreSQL tests. Production polling and broker signaling belong to Phase 4.2. A later crash between sending and recording acknowledgment can cause redelivery, so the stable event ID remains necessary for consumer deduplication.

## Cutover

Pause transfer writers and drain their transactions before applying V8 and the runtime grants. Resume creation on the outbox-capable build. If the rollout fails after V8, keep creation paused until a compatible writer is ready. This preserves the database guarantee and avoids creating history that would need backfill.

[ADR 0014](0014-kafka-transfer-event-delivery.md) records the Kafka publisher and consumer decisions. It uses the existing claim and acknowledgment operations.

[ADR 0015](0015-event-failure-recovery.md) extends claim eligibility with durable retry timing, fenced parking, and audited release.
