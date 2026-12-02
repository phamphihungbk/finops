# Design

## Context

The [proposal](proposal.md) and [delta spec](specs/transfer-reversals/spec.md) define Phase 3.7. Existing transfer and journal rows are immutable. PostgreSQL verifies the transfer-to-journal relationship and updates projections when a journal seals. [ADR 0009](../../../../docs/adr/0009-internal-transfer-transaction.md), [ADR 0010](../../../../docs/adr/0010-postgresql-transfer-concurrency.md), and [ADR 0011](../../../../docs/adr/0011-transfer-idempotent-replay.md) govern the existing write, retry, and replay paths.

The discussion confirmed the authorization, window, account status, manual retry, replay, reason, visibility, and rollout policies. The technical choices below are proposed for explicit design review.

## Goals / Non-Goals

Use the existing Transfer, Account, and Ledger boundaries to append one complete inverse effect with a durable audit record. Support recovery from a lost success response. The scope excludes partial reversals, payment reversals, holds, automatic resubmission after a business rejection, and a general audit platform.

## Decisions

### Persist a separate immutable reversal

Transfer owns a reversal row linking a completed original transfer to its reversal journal. Store a reversal ID, original transfer ID, reversal journal ID, recording time, authenticated operator identity, trimmed reason, and success replay data. A unique constraint on the original transfer ID protects the business effect across all admins and request keys. Scope request-key uniqueness separately by authenticated admin identity and reversal operation. Authenticated identity comes from the verified issuer and subject, with no customer UUID assumption and no actor accepted from the request body.

Ledger posts a dedicated reversal journal source with the reversal ID as its business reference. It derives the exact inverse from the original sealed journal. Preserve positive minor-unit magnitudes, currency, and ledger accounts, and swap the debit and credit directions. The original two customer liabilities already exist. A missing liability or original journal is an integrity failure. The existing seal trigger remains the sole projection writer and retains independent range and nonnegativity checks. Customer available balance equals booked balance in this phase.

Use a new Flyway migration for the reversal table, source type, and deferred reciprocal checks. PostgreSQL must reject orphan or mismatched reversals and reversal journals, including a purported inverse with missing, extra, or incorrect posting lines. Constrain the reversal journal link to be unique. Protect the reversal and journal from update, delete, and truncate, and limit runtime grants to the required operations. Application authorization and lifecycle checks remain at their module boundaries. Updating the original row would weaken its immutability contract and complicate historical response replay. A generic admin journal writer would also grant more authority than this operation needs.

### Keep the write in one Read Committed transaction

Authenticate and validate the request first. Transfer owns the transaction. Resolve any committed request-key match in the admin's scope. For a new attempt, read the immutable original and lock both Account rows in PostgreSQL UUID order. Recheck committed collisions after waiting, then check both account states and the deadline using an injectable UTC clock sampled after the locks. The valid interval ends at the instant seven 24-hour days after the recorded completion time. Use that sampled time for the reversal record and journal, at PostgreSQL precision. A transaction-start timestamp would accept a request that crossed the deadline while waiting.

Claim the reversal with its replay data, then call a transaction-required Ledger operation. Ledger locks both projections in ledger UUID order and checks current funds on the original recipient and the range of the resulting credit on the original sender. Seal and complete in the same transaction. Map expected Ledger rejections after rollback. Return success only after commit and deferred checks. Calls use the same transaction-bound JDBC connection on the request thread. A retry or competing insert uses a fresh Read Committed statement to resolve a committed key or original-transfer collision. Use existing whole-transaction retry semantics for confirmed PostgreSQL deadlock or serialization rollback only. Each new attempt resamples time and checks current state. Unknown commit outcomes are recoverable by client replay.

### Keep replay and current views separate

Propose `POST /api/v1/transfers/{transferId}/reversals` with `Idempotency-Key` and a reason body, gated in Spring Security and MVC by `finops.transfers.reversals.enabled`. Enable it in the test profile and leave it off by default elsewhere. Persist a versioned fingerprint of the original transfer ID and trimmed reason plus the original success result atomically. A matching request returns that result with `Idempotency-Replayed: true`, after current admin authorization. A key mismatch takes precedence over an original-transfer conflict. Reusing the creation key namespace would conflate two operations with different actors and payloads.

Read the reversal timestamp from the committed linked row in the same snapshot as transfer detail and history. Propose a nullable `reversedAt` field that signals reversal when populated, preserving status, redaction, and pagination semantics. Keep the audit actor and reason out of customer responses and logs. A prior creation replay still returns its stored snapshot. Rewriting the stored snapshot would violate Phase 3.6 replay guarantees.

## Risks / Trade-offs

- Concurrent spending or blocking can make a still timely reversal ineligible. Ordered locks give each operation a clear position, and PostgreSQL integration checks should exercise both orderings.
- A reversal row and a journal assembled in the same transaction still need database enforcement against malformed direct writes. Validate deferred checks with the restricted runtime role.
- Free text can contain sensitive data. Limit it to the reversal audit record and keep it out of customer responses and ordinary logs. Phase 3.7 does not introduce a separate audit UI.
- Existing transfer timestamps are recorded operation times. They cannot establish commit ordering and are used here only for the agreed deadline.

## Migration Plan

Apply the additive migration and runtime grants before enabling the reversal route. Verify fresh schema generation and an upgrade with existing transfers and replay records. Disable the flag if rollout must stop. Keep committed reversals, their audit records, and the schema that supports reads. Do not remove the migration or rewrite history as an operational rollback.

Record the accepted reversal-specific decisions in a new ADR and link it to ADRs 0009–0011. Verify the cases listed in [tasks.md](tasks.md) before requesting human review. Keep observed implementation results and learner evidence separate.
