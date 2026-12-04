# ADR 0020 — Durable payment outcome recovery

Accepted following explicit Phase 5.5 design approval. Archive approval was received on 2026-12-04. See the [OpenSpec design](../../openspec/changes/archive/2026-12-04-phase-5-5-ambiguous-outcomes-and-recovery/design.md).

## Durable ownership

Payment owns separate outcome and recorded-reversal work, uniquely identified by payment and kind. Work commits with its producer. A PostgreSQL-timed dispatch window protects the live submitting invocation. Its original fence can close the window, and PostgreSQL expiry handles abandonment. Neither transition establishes provider outcome. The migration seeds drained V16 work without mutating financial history or Payment evidence. [V17](../../src/main/resources/db/migration/V17__payment_recovery.sql)

One short Read Committed claim per instance selects the oldest eligible unlocked work by due time and ID. Each committed claim spends one attempt and persists its next eligibility. Defaults are eight attempts, five seconds initial delay with jitter, five minutes maximum, and a 30-second lease. Takeover requires both due time and lease expiry. A replaced or exactly expired claim cannot mutate recovery state. Exhausted abandoned work is evaluated against durable effects before handoff.

## Evidence and effects

Prefer committed terminal evidence and known saved effects. Only authenticated status against the original pin and immutable intent may supply missing evidence. Status uses HTTP outside JDBC and cannot dispatch, repin, or initiate reversal. Pending, `NOT_EXECUTED`, stale consistent status, and transient failure preserve holds and use the persisted budget. Pin mismatch, conflicts, and exhaustion enter durable reconciliation.

Record evidence under the current Payment row lock and live claim in a separate commit. Apply uses the guarded Phase 5.4 operations and commits completion with the effect. Acquire Account and sorted Ledger balances before Payment and work. A lost commit response leaves subsequent recovery to rediscover the saved result. [Transaction ADR](0003-transaction-and-delivery-boundaries.md) · [Settlement ADR](0019-payment-settlement-and-reversals.md)

## Activation and diagnostics

Default to disabled independently from provider HTTP and local apply. Disabled capabilities exclude work that requires them. Use a coordinated pause and drain before migrating and upgrading writers. A dedicated diagnostics role can read sanitized state and journal correlation. Recovery workers mutate through guarded functions with execute grants. Phase 6.1 owns requeue and manual resolution. [Runbook](../phases/5.5.md#activation-and-rollback)

[ADR 0021](0021-payment-reconciliation.md) records the reconciliation evidence and operator boundary.
