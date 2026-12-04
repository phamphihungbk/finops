# Phase 5.4 — Settlement and Payment Reversals

## Why

[Phase 5.3](../../../../docs/phases/5.3.md) durably records provider evidence while the payment and its full hold remain unresolved locally. [Phase 5.4](../../../../docs/phases/5.4.md) applies a confirmed outcome exactly once and preserves the audit trail when the provider later confirms a reversal.

## What Changes

- Add trusted internal outcome apply against committed terminal evidence. Exact success consumes the full hold, debits the customer liability, credits existing EUR simulation cash, and marks the payment `SETTLED` in one transaction. Confirmed rejection releases the hold and marks the payment `REJECTED` without a journal.
- Add an authenticated, read-only reversal lookup against the original pinned simulator instance. Record the first verified confirmation immutably before a separate reversal apply. Keep simulator advancement and confirmation generation in the test harness.
- Apply one confirmed full reversal per settled payment. Append an exact inverse journal and mark the payment `REVERSED`. Preserve the original evidence, settlement journal, and consumed hold.
- Require PostgreSQL to enforce both directions of the lifecycle, hold, evidence, and journal relationships, including for permitted SQL. Use authorized duplicate-first outcomes and the existing confirmed-rollback retry policy.
- Keep apply disabled until all serving instances understand the new journal classifications. Preserve existing terminal evidence and holds through migration. Partial capture, a separate clearing account, customer or admin routes, provider reversal initiation, polling, and durable recovery are outside this phase.

## Capabilities

### New Capabilities

- `payment-settlement-and-reversals` defines local application of confirmed payment outcomes, recording provider reversal confirmations, and atomic reversal of a settled payment.

### Modified Capabilities

The existing [payment state machine](../../../specs/payment-state-machine/spec.md), [balance reservations](../../../specs/balance-reservations/spec.md), and [simulated provider integration](../../../specs/simulated-provider-integration/spec.md) describe their phase-specific boundaries. This capability adds the later financial effect while preserving the original observation, hold, and dispatch contracts.

## Impact

- Payment owns authority, lifecycle, evidence, and apply orchestration. Ledger owns holds, postings, and booked projections. Account eligibility remains a gate for new submission. Applying a confirmed outcome or reversal preserves any existing Account block.
- A forward migration introduces settlement and reversal journal classifications and guarded operations. Deployment sequencing matters because older Ledger readers cannot interpret the new classifications.
- The only new simulator operation is authenticated reversal lookup. It uses the original instance pin, performs no financial write, and exposes no test controls in the normal process.
- Explicit approval of the named design is required before implementation. Sync and archive require a separate review. [Approval gates](../../../../AGENTS.md#openspec-approval-gates)

## Architecture documentation impact

- Update [PostgreSQL relationships](../../../../docs/architecture.md#postgresql-relationships) for the outcome receipt, reversal evidence, applied reversal, and reciprocal journal links. Check the diagram against constraints, grants, and direct-SQL rejection tests.
- Update [module ownership](../../../../docs/architecture.md#module-ownership-and-allowed-directions) and [write and recovery paths](../../../../docs/architecture.md#write-and-recovery-paths) for Payment orchestration and Ledger posting. Check public APIs and Modulith dependency evidence.
- Extend [payment intent and provider evidence](../../../../docs/architecture-workflows.md#payment-intent-and-provider-evidence) with outcome application and add a reversal lookup, recording, and application workflow. Verify the diagrams against the actual transaction boundaries, pin and HTTP tests, lock races, and rollback tests.
- Record the final choices in a new ADR linked from the relevant transaction, payment evidence, reservation, and provider ADRs. Update affected invariants, phase progress, and learning separately. Render affected diagrams and resolve links before archive.
