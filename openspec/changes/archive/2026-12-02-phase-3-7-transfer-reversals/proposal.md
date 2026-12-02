# Proposal

## Why

FinOps can complete and replay internal transfers, but operators cannot correct one through the Ledger today. [Phase 3.7](../../../../docs/phases/3.7.md) adds an auditable full reversal after the concurrency and replay work verified in Phases 3.5 and 3.6.

## What Changes

- Allow admins with the existing `accounts:admin` scope to reverse an eligible internal transfer through a separately enabled endpoint. Store the authenticated actor and a required trimmed reason of 1–250 characters with each committed reversal.
- Require both accounts to be active and check the seven-day elapsed window from the original recorded completion time after acquiring both account locks. Recheck funds under lock on every new attempt. An admin can retry manually after an insufficient-funds rejection within the original window.
- Append one full inverse journal and commit it with the reversal record and balance projections. Preserve the original transfer and journal.
- Replay a committed result for the currently authorized same admin, key, transfer, and normalized reason even after expiry or an account block. A new key for an already reversed transfer receives `already-reversed`.
- Show both participants the reversal and its timestamp in existing transfer detail and history. Keep the actor and reason in the operator audit record.

## Capabilities

### New Capabilities

- `transfer-reversals` covers reversal eligibility, posting, duplicate prevention, replay, and visibility.

### Modified Capabilities

## Impact

Transfer orchestrates the operation using Account's lifecycle locks and Ledger's posting and projection boundaries. The change affects PostgreSQL constraints and runtime grants, Spring Security and MVC, transfer queries, and OpenAPI. It preserves exact amounts, nonnegative customer balances, immutable history, and atomic financial effects. Scope is limited to full reversals of completed internal transfers.

The [implementation progress record](../../../../docs/implementation-progress.md#phase-36-verification) provides the prior verification baseline. This change requires explicit human approval of the named design before implementation and explicit human review and approval before spec sync or archive under [AGENTS.md](../../../../AGENTS.md).
