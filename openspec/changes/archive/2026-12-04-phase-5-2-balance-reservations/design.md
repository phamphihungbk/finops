# Phase 5.2 design — Balance Reservations

## Context

[ADR 0016](../../../../docs/adr/0016-payment-domain-and-state-machine.md) separates Payment lifecycle from provider evidence. [V13](../../../../src/main/resources/db/migration/V13__payment_state_machine.sql) creates `CREATED` intents and guards observation writes with the Payment row lock. `SUBMISSION_STARTED` is fixture-only. [ADR 0008](../../../../docs/adr/0008-ledger-balance-projection.md) makes the journal seal the sole ordinary booked-balance writer. [LedgerTransfers](../../../../src/main/kotlin/com/finops/ledger/LedgerTransfers.kt) checks transfer and reversal debits against booked balance today. The [runtime grants](../../../../scripts/grant-ledger-runtime.sql) allow ordinary SQL journal assembly and sealing, so service-layer enforcement alone cannot protect holds.

## Goals / Non-Goals

**Goals**

- Enforce paired Payment and hold state through PostgreSQL, including for permitted SQL.
- Keep the journal and booked projection authoritative while all spend paths compute availability from the same holds.
- Verify reserve, cancellation, and atomic consumption with independently observable commits and rollbacks.

**Non-Goals**

- Payment HTTP exposure, cancellation of an unreserved intent, partial holds, automatic expiry, and a materialized reserved balance.
- Provider dispatch, production settlement and its clearing model, post-submission rejection handling, reversals of payments, and recovery. Their roadmap boundaries remain in [Phases 5.3–5.5](../../../../docs/roadmap.md).

## Decisions

### Hold storage and module ownership

Ledger owns a table of holds with one durable binding per payment. Use the Payment ID as the unique reservation correlation, a foreign key to the source Ledger liability, and immutable exact minor units and currency matching the payment intent. Preserve released and consumed records to distinguish a prior hold from no hold. Index active records by liability. Use the existing Money range and currency checks and wide arithmetic before narrowing. A missing liability on an unfunded account implies zero and is insufficient for a positive hold. A missing projection for an existing liability is an integrity failure.

Payment orchestrates financial transitions through Ledger's public API. Ledger Kotlin code depends on Account and Shared. It receives reservation identity and money as inputs without importing Payment types or querying Payment repositories. PostgreSQL may enforce cross-table identity and lifecycle constraints. Direct aggregation keeps the hold records authoritative and avoids an additional projection writer and repair path.

### Commands and state

Reserve and cancel take the initiating customer, payment ID, and expected version. Verify current ownership before exposing a duplicate or rejection reason. For new reservations also verify source currency and active status under lock. Read the amount, currency, and source from the immutable intent.

| Operation | Locked state | Outcome |
| --- | --- | --- |
| Reserve | `CREATED`, matching version and eligible funds | Insert one active hold and advance to `RESERVED` |
| Reserve | `RESERVED`, matching command and authorized owner | Return the existing hold, including with a stale version or a subsequently blocked account |
| Reserve | `CANCELLED` or `SUBMISSION_STARTED` | Reject without recreating a hold |
| Cancel | `RESERVED`, matching version and authorized owner | Release the hold and advance to `CANCELLED`. An Account block does not obstruct cancellation |
| Cancel | `CANCELLED`, matching command and authorized owner | Return the existing cancellation result, including with a stale version |
| Cancel | `CREATED` or `SUBMISSION_STARTED` | Reject without financial change |

Every state change increments Payment's version once. Exact retries, business rejections, and rollback preserve row contents, versions, and timestamps. Insufficient funds leaves the same intent retryable. Cancellation ends the intent. Blocking an Account prevents new reservations and leaves active holds in place. No timer changes hold state. Post-submission pending or ambiguous evidence retains the hold. Confirmed rejection authorizes release only when Phase 5.4 applies it atomically. Confirmed success awaits consumption with the booked debit. The current evidence operation remains evidence-only.

### Transaction ownership, ordering, and retries

The reserve and cancel entry points own their Read Committed transaction attempts and reject an ambient transaction, mirroring [Transfer's transaction boundary](../../../../src/main/kotlin/com/finops/transfer/internal/TransferTransaction.kt). Resolve immutable routing data first. In each attempt acquire Account → Ledger balance → Payment → hold mutation. Re-read state and version under the Payment lock. Make hold calculations in a fresh statement after acquiring the balance lock, so a waiter sees the preceding holder's committed mutation. The zero-funds path can reject under the Account lock when no liability exists. For operations touching several accounts or projections, retain the established UUID ordering within each lock tier. Payment-only provider evidence can lock Payment without acquiring earlier locks later. The future submission-start transition must exclude cancellation on the same Payment lock while it proves the reserved state. No provider I/O occurs in these transactions.

Use the Transfer retry contract from [ADR 0010](../../../../docs/adr/0010-postgresql-transfer-concurrency.md). There are three total attempts with existing bounded jitter outside the transaction. Only SQLSTATE `40P01` or `40001` with observed rollback completion permits a retry. The transaction template and JDBC cleanup must finish before the next attempt starts. Reuse the original actor, payment ID, and expected version and decide again from committed state. Preserve interruption and failure causes. Unknown commit outcomes are surfaced to the caller. A manual retry uses the duplicate-first check after verifying ownership.

### Booked and available balance enforcement

Continue to apply booked deltas through journal sealing. The Ledger balance query reads booked and the hold sum in one database snapshot. The application rejects a transfer or reversal early from current available funds under the relevant balance locks, using booked balance for recipient range. Its transactional rejection leaves no transfer, reversal binding, outbox effect, or provisional provisioning.

A forward migration strengthens the seal boundary for each affected customer liability. After acquiring its projection row in the existing order, read current active holds and check the post-journal booked value against that sum using wide arithmetic. Check all permitted debit paths, including SQL sealing outside the service. Enforce the write isolation contract at the guarded boundary so a raw writer cannot use an older repeatable snapshot to bypass the fresh-read check. Keep application reads compatible with their existing read-only snapshot. SQL guard paths that take Ledger locks must never reverse the lock order by subsequently seeking Account or Payment locks. Existing journal balance, source, immutability, and relationship guards continue to apply.

### Database lifecycle guard and the consumption fixture

Give the non-owning runtime role execution access to guarded transitions and the reads it needs. Deny direct hold DML and direct Payment mutation. Guard legal old-to-new transitions and immutable hold identity. Use commit-time checks where coordinated intermediate writes would otherwise appear inconsistent. Check both directions of the relationship, and serialize every operation that can change the active hold sum on the same projection lock used for debits. A single-sided call or SQL write cannot commit an orphan or a mismatched lifecycle. The sealed journal links a consumed hold to exactly one payment-backed debit with the exact source, currency, and amount. A debit cannot discharge two holds. A generic transfer or reversal is not valid proof of consumption.

Use a migration-owner fixture in an isolated PostgreSQL test database to stage submitted/successful payment evidence and a matching settlement journal. If the fixture requires a journal classification, permit it only in that isolated database. Keep real sealing, projection, hold, and commit-time integrity checks active in the fixture. The settlement commit must reflect a compatible terminal payment, consumed hold, and sealed debit. It can stage consumption ahead of journal sealing inside the transaction so the seal check still protects every other active hold. The commit-time linkage rejects missing, mismatched, or reused debits. No ordinary application grant, operation, provider call, or production journal classification enables test settlement. Phase 5.4 owns the production settled transition, clearing model, and invocation.

### Verification and decision record

Use PostgreSQL Testcontainers with independent sessions, held locks, and barriers to prove the winner and loser in both commit orders for new holds against transfers and reversals. Exercise an independent reconstruction from sealed postings and persisted active holds after commits and rejections. Compare booked and available amounts and validate absence of unrelated writes. Exercise database privileges under the ordinary role and deliberately construct inconsistent paired states in privileged fixtures with guards enabled. Verify the new Modulith dependency and retain existing transfer, reversal, and retry regression coverage.

Record the accepted reservation boundary in a new Phase 5.2 ADR, linked from [ADR 0003](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md), [ADR 0008](../../../../docs/adr/0008-ledger-balance-projection.md), and [ADR 0016](../../../../docs/adr/0016-payment-domain-and-state-machine.md). Update affected architecture and invariant sections after verification. The learning walkthrough should cover held versus booked funds, snapshot freshness after lock waits, permission boundaries, rollback, and ambiguous provider outcomes. Track evidence of learner understanding separately.

## Risks / Trade-offs

- A paused or ambiguous payment can tie up funds indefinitely. Phase 5.5 owns operational recovery.
- Summing holds takes work proportional to the active holds on a liability. Index active rows and keep the lock scope short. Revisit a projection only with measured evidence.
- A per-account lock serializes conflicting operations. Fixed ordering and bounded retries limit failure amplification. Database lock waits can still affect latency.
- Guarded application paths and SQL are both part of the boundary. Prove the seal guard and paired lifecycle checks using committed effects, actual role grants, and both orders of the relevant races.

## Migration Plan

1. Pause financial writes and drain in-flight transactions. Stop older balance-serving instances from serving traffic across hold activation.
2. Apply the forward migration and runtime grants as the migration owner. Preserve existing intents, provider IDs, journals, projections, and business history. No holds are backfilled. Detect any pre-existing submitted payment in the target database, since the V13 production runtime cannot create one, and resolve it before activation. Later-stage test fixtures must satisfy the new hold invariants.
3. Deploy hold-aware code everywhere. Verify schema, grants, funds checks, and balance reads during rollout. Resume financial writes and allow the first reservation only after all serving instances are hold-aware.
4. If rollout fails before any hold commits, keep writes paused and recover with a compatible schema and binary before resuming. After any hold commits, retain the data and guards and pause affected traffic while fixing forward. Older booked-only readers are incompatible with live holds.
