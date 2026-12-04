# Phase 5.5 — Ambiguous Outcomes and Recovery

## Why

[Phase 5.3](../../../../docs/phases/5.3.md) durably allocates a submission attempt before HTTP, and [Phase 5.4](../../../../docs/phases/5.4.md) applies committed evidence explicitly. A crash or uncertain response can leave the payment started with an active hold, or leave a verified reversal unapplied. [Phase 5.5](../../../../docs/phases/5.5.md) needs bounded, durable recovery for those gaps.

## What Changes

- Create a PostgreSQL recovery work record atomically with submission start or reversal confirmation. Seed missing records for existing unresolved payments and recorded unapplied reversals without changing evidence, holds, or financial history.
- Keep unresolved payments eligible even when no ambiguity was recorded. Wait for the submitting invocation to close its durable dispatch window or for the window to expire.
- Claim one eligible item at a time per FinOps instance using a short PostgreSQL lease. Require its current, unexpired token for recovery writes. Use the existing duplicate-first financial operations and commit a recovery apply together with work completion. Evidence records separately.
- Apply stored evidence locally first. Otherwise, query status on the original authenticated pinned simulator. `NOT_EXECUTED` never permits resubmission or hold release. The worker applies recorded reversal confirmations locally and leaves discovery explicit.
- Persist the retry count and jittered schedule across workers. Hand off a pin mismatch, contradictory evidence, or exhausted budget to durable reconciliation with restricted read-only diagnostics. Unresolved holds remain active.
- Keep recovery default-off and skip work that requires a deliberately disabled capability without charging an attempt. Coordinate cutover before enabling the worker. Manual resolution and requeue belong to [Phase 6.1](../../../../docs/phases/6.1.md).

## Capabilities

### New Capabilities

- `payment-recovery` defines durable payment outcome and reversal work, pinned read-only probing, fenced application, and reconciliation handoff.

### Modified Capabilities

The [submission](../../../specs/simulated-provider-integration/spec.md), [balance reservation](../../../specs/balance-reservations/spec.md), and [settlement and reversal](../../../specs/payment-settlement-and-reversals/spec.md) specs describe existing authority and financial effects. This capability adds recovery without changing those effects, original provider identity, or hold release rules.

## Impact

- Payment owns work scheduling, evidence orchestration, and reconciliation handoff. Ledger retains control of holds, booked projections, and sealed postings.
- A forward migration introduces work, dispatch window, and claim state. Runtime grants separate worker mutation from read-only diagnostics. No new provider submission or reversal initiation path is introduced.
- Explicit approval of the named design is required before implementation. Sync and archive require a separate review. [Approval gates](../../../../AGENTS.md#openspec-approval-gates)

## Architecture documentation impact

- Update [module ownership](../../../../docs/architecture.md#module-ownership-and-allowed-directions), [write and recovery paths](../../../../docs/architecture.md#write-and-recovery-paths), and [PostgreSQL relationships](../../../../docs/architecture.md#postgresql-relationships) from the work schema, grants, application orchestration, and Modulith checks.
- Extend [payment intent and provider evidence](../../../../docs/architecture-workflows.md#payment-intent-and-provider-evidence) with the dispatch window. Add a recovery workflow showing pinned status, separate evidence recording, fenced local apply and completion, and read-only handoff. Check the diagrams against real HTTP and PostgreSQL fault-window tests.
- Add a decision ADR and update the affected financial invariants, phase progress, and learning record independently. Render affected diagrams and resolve links before archive.
