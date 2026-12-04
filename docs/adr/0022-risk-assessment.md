# ADR 0022 — Risk assessment

Accepted following explicit Phase 6.2 design approval. Archive approval was received on 2026-12-04. See the [OpenSpec design](../../openspec/changes/archive/2026-12-04-phase-6-2-risk-assessment/design.md).

## Gross admission budget

New internal transfers and outbound payment reservations share per-transaction and daily caps by currency. Usage belongs to the initiating customer and currency. The final cross-day budget lock serializes both paths. PostgreSQL samples its own admission time after taking the lock and stores the UTC date on the charge. The original charge survives cancellation, rejection by the payment provider, settlement, recovery, and reversal.

## Authority and transaction boundary

Ask the authenticated HTTP simulator for a versioned decision before starting a financial transaction. The simulator and the restricted PostgreSQL verifier share the HMAC-SHA-256 signing key. PostgreSQL authenticates the envelope, reconstructs the exact command fingerprint, and requires a matching immutable charge at every new financial commit after cutover. The runtime has execute access to the guard. Separate actor-attributed controls administer policy, keys, and activation.

Preserve exact authorized replays and recheck competing results under the existing financial locks. Reuse an unexpired decision across confirmed aborts. Count expiry in the same three attempts and refresh only after rollback and JDBC cleanup. Surface unknown commit outcomes so a caller can use the existing replay path.

Activate at a coordinated UTC day boundary without historical charges. Operational rollback pauses new authorizations and keeps database enforcement, history, and existing Payment lifecycle and recovery available.

[Transaction boundaries](0003-transaction-and-delivery-boundaries.md) · [Concurrency](0010-postgresql-transfer-concurrency.md) · [Replay](0011-transfer-idempotent-replay.md) · [Reservations](0017-balance-reservations.md) · [Settlement](0019-payment-settlement-and-reversals.md) · [Runbook](../phases/6.2.md#operations-and-cutover)
