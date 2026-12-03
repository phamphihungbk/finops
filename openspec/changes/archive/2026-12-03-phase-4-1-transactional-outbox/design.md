# Phase 4.1 design

**Status** — Implementation approved on 2026-12-03. Archive approved on 2026-12-03.

## Context

[ADR 0003](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md) places the event in the financial database commit and external delivery outside it. [TransferService](../../../../src/main/kotlin/com/finops/transfer/TransferService.kt) claims the immutable transfer and replay binding, then calls Ledger to seal the journal. [TransferTransaction](../../../../src/main/kotlin/com/finops/transfer/internal/TransferTransaction.kt) retries only after confirmed abort and JDBC cleanup. [V5](../../../../src/main/resources/db/migration/V5__internal_transfers.sql) already enforces reciprocal transfer and journal linkage, including through the [restricted runtime role](../../../../scripts/grant-ledger-runtime.sql).

## Goals / Non-Goals

**Goals**

- Enforce one completion event per new internal transfer through the application and permitted SQL.
- Make bounded claims and acknowledgments safe under concurrency and recover stalled claims through expiry.

**Non-goals**

Reversal and funding events, new HTTP behavior, historical backfill, Kafka and production polling, renewal and early release, cleanup and replay. Kafka encoding, broker integration, and consumer deduplication belong to [Phase 4.2](../../../../docs/phases/4.2.md). Failure classification and delivery recovery beyond expiry belong to [Phase 4.3](../../../../docs/phases/4.3.md).

## Decisions

### Producer and transaction boundary

Transfer defines `TransferCompleted` v1 and generates one expected UUID for the new-transfer attempt. On the successful new-write branch, persist that ID on the provisional transfer, call Ledger, then append the event through an Outbox API requiring the caller's existing transaction. Spring and jOOQ use the same transaction-bound JDBC connection on the same thread. An exception while building or appending the event propagates and aborts the attempt. Only a committed event ID is exposed to workers. The existing confirmed-abort retry can construct a fresh ID for a rolled-back attempt. An idempotent replay or business-reference conflict exits without appending.

Outbox owns its persistence and worker operations. Transfer depends on the Outbox append API, and Outbox has no Kotlin dependency on Transfer internals. Verify this direction with Modulith. Preserve the Account-then-Ledger lock order, exact Money, the authority of sealed postings, synchronous projection updates, current authorization, and HTTP activation. Outbox workers lock only outbox rows and perform no financial operations. See [ADR 0010](../../../../docs/adr/0010-postgresql-transfer-concurrency.md), [ADR 0011](../../../../docs/adr/0011-transfer-idempotent-replay.md), and the [financial invariants](../../../../docs/financial-invariants.md#enforcement).

An after-commit listener would leave a crash window. A separate transaction could commit an event without a financial effect. Keeping event construction in Transfer and enforcing its link in PostgreSQL preserves transactional atomicity while keeping the business contract in application code.

### Reciprocal link and cutover

Use a new Flyway migration. Add a nullable expected-event UUID to the immutable transfer table. Leave pre-cutover rows unchanged. An insert guard requires the UUID on every new row. Existing immutability protection prevents adding the UUID to an old row later. Typed outbox columns carry the five event fields. The table admits only `TransferCompleted` with version `1` in this phase.

Use a deferred transfer-to-outbox foreign key on the expected UUID. Use the reciprocal outbox-to-transfer key across transfer ID, event ID, and occurrence time, referencing transfer ID, expected event ID, and completed time. PostgreSQL then verifies the exact relationship without comparing JSON. A primary key on event ID and the reciprocal key constrain each transfer to one event. New transfers cannot omit the event, and historical transfers cannot acquire one. A backdated completion timestamp leaves the insert guard in force. Separate database recording time from business completion time and from the publication timestamp. Keep all timestamps as instants. See [PostgreSQL constraints](https://www.postgresql.org/docs/17/ddl-constraints.html).

### Lease state and database clock

Store recording time and delivery metadata separately from the event. Pending rows have no lease or publication timestamp. Leased rows have a token and expiry and no publication timestamp. Acknowledged rows have a publication timestamp and neither lease field. Enforce those combinations in PostgreSQL. History and acknowledgment stay durable, keeping the transfer link and uniqueness effective.

- **Claim.** Validate batch size and lease duration before touching rows. Use a short transaction with ordered `FOR UPDATE SKIP LOCKED` to select at most the requested number of committed, unpublished rows with no lease or an expired lease. Sort by recording timestamp and event ID for both selection and the returned batch. Use database time for eligibility and sample the lease start after selecting and locking candidates. Assign a fresh UUID token per selected row. A proposed implementation detail is to pass an integer lease duration in milliseconds, bounded to 1,000 through 300,000 inclusive.
- **Committed visibility.** Independent sessions only see committed outbox rows. PostgreSQL also exposes a transaction's own inserts. Keep an internal database-stamped top-level insertion transaction ID so the guarded claim operation can exclude its own uncommitted rows even through permitted SQL. This metadata is outside the event contract. Compare only to the current transaction ID and avoid relying on retained transaction status. [PostgreSQL transaction ID functions](https://www.postgresql.org/docs/17/functions-info.html#FUNCTIONS-INFO-SNAPSHOT)
- **Acknowledge.** Lock the row, then sample actual database time. A matching token with `now < expiresAt` transitions the row to acknowledged and clears the lease. At equality the event is reclaimable and acknowledgment returns `NOT_CURRENT_CLAIM`. Missing, pending, expired, superseded, and already acknowledged rows return that same outcome without changes. Transaction-start time would let a waiting worker acknowledge past its deadline. [PostgreSQL time functions](https://www.postgresql.org/docs/17/functions-datetime.html#FUNCTIONS-DATETIME-CURRENT)
- **Transaction ownership.** Claim and acknowledgment each reject an ambient application transaction and run in their own short Read Committed transaction. Return only after commit. SQL callers own their surrounding transactions and must commit the claim before acting on it. Phase 4.1 uses explicit PostgreSQL test workers. A future broker call runs between claim and acknowledgment commits.

A stable claim preference does not serialize delivery. Locked rows can be skipped, and an expired lease can allow redelivery with the same event ID. The lease fences database acknowledgment. It cannot revoke an external call already started. No sweeper, lease renewal, or early release is needed. [PostgreSQL locking](https://www.postgresql.org/docs/17/sql-select.html#SQL-FOR-UPDATE-SHARE)

### Runtime privileges

Use the existing dedicated non-owning runtime role. The append path may supply only immutable event columns. PostgreSQL supplies recording time, insertion transaction identity, and initial delivery state. Worker writes use narrow migration-owned `SECURITY DEFINER` functions with schema-qualified objects and a fixed safe search path. Revoke public execution and grant execution to the runtime role. Deny direct updates, deletes, and truncation. An ordinary SQL writer with the prescribed grants must satisfy the same event linkage and worker predicates. Privileged migration owners remain responsible for protecting schema and role configuration. [Existing narrow lock function](../../../../src/main/resources/db/migration/V5__internal_transfers.sql#L120) · [PostgreSQL function security](https://www.postgresql.org/docs/17/sql-createfunction.html)

## Risks / Trade-offs

- Bidirectional checks add indexes and commit-time work. Prove permitted SQL coverage and inspect the bounded claim query and indexes on PostgreSQL. Report measured results only.
- An acknowledged row stays tied to its transfer. Table growth is a later retention decision. Broker downtime and exactly-once consumer effects are outside the evidence for this slice.
- The recording clock supplies claim preference. It does not imply database commit order or future broker delivery order.

## Migration Plan

1. Pause transfer creation and drain in-flight transfer transactions and other permitted transfer writers.
2. Apply the new Flyway migration and grants. Preserve applied migrations and leave pre-cutover records untouched.
3. Deploy the outbox-capable writer, verify the migration and restricted role, then resume transfer creation. Old writer versions cannot commit new transfers once the guard is active. If rollout fails, keep creation paused until an outbox-capable build is ready, preserving the schema and event guarantee.

## Verification and ADRs

Use PostgreSQL Testcontainers with independent committed snapshots and barrier-controlled worker schedules. Extend the Phase 3.8 evidence to cover event visibility, replay, and confirmed rollback. Check fresh and upgraded schemas, restricted-role SQL, stale acknowledgments, exact expiry, claim and acknowledgment commit failures, and Modulith dependency direction. Run focused tests, the complete Gradle build, and strict OpenSpec validation.

After approval, propose a dedicated outbox ADR linked from ADR 0003. Preserve the accepted transfer concurrency, idempotency, and reversal decisions. Record implementation evidence and limits separately from learner evidence.
