# Phase 3.5 — Database concurrency

## Why

Phase 3.4 serializes competing transfers and tests rollback, but a PostgreSQL deadlock or serialization abort currently reaches the caller without retry. A shared lock protocol and bounded recovery must be verified before Phase 3.6 can consider enabling the transfer API.

## What Changes

- Verify Account, Transfer, and Ledger writers against a single documented lock order. Preserve eligibility and funds checks under lock.
- Retry the complete internal transfer in a fresh transaction after a confirmed retryable PostgreSQL abort. Reuse the actor and business reference and recompute transaction-dependent decisions.
- Add deterministic regression scenarios for lost updates, competing debits, lifecycle races, deadlock recovery, and retry exhaustion. Compare the candidate locking approaches in PostgreSQL tests or disposable experiments.
- Preserve the existing HTTP activation gate. Full request replay, reversals, a standalone withdrawal feature, payments, and other later-phase work stay outside this change.

## Capabilities

### New Capabilities

- `financial-concurrency` covers coordination of concurrent financial and lifecycle operations and recovery from confirmed aborted transfer transactions.

### Modified Capabilities

The main spec catalog is empty. This change introduces its first capability contract.

## Impact

[Phase 3.5](../../../../docs/phases/3.5.md) touches the Transfer orchestration boundary and the Account and Ledger lock protocol. The affected [financial invariants](../../../../docs/financial-invariants.md) are nonnegative available funds, one posting effect per operation, balanced immutable postings, atomic financial effects, and projection consistency. Authorization and module boundaries remain part of the regression checks. No new dependencies are proposed.

**Status** — Design approved. See the [implementation progress record](../../../../docs/implementation-progress.md#phase-35-verification) for verification and review status.
