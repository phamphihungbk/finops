# Phase 6.1 — Reconciliation

## Why

[Phase 6.1](../../../../docs/phases/6.1.md) and [FR-06](../../../../docs/requirements.md#functional-requirements) call for repeatable comparisons between FinOps and the simulated provider. [Phase 5.5](../../../../docs/adr/0020-payment-outcome-recovery.md) parks unresolved work in PostgreSQL, and the simulator's current per-request lookup cannot enumerate provider-only executions or attest to window coverage.

## What Changes

- Add an authenticated, read-only simulator snapshot export of original executions with stable pagination, bounded lookups against the same snapshot, and explicit coverage. Record unverifiable intervals and key checks as coverage gaps.
- Use UTC half-open windows based on FinOps submission start and provider first execution. Match across windows by original simulator instance and provider request ID.
- Persist provider pages with their checkpoints, freeze internal inputs, and preserve both capture times. Replay saved inputs exactly and use fresh captures to evaluate late evidence.
- Record stable findings, distinguish duplicate source records from transport replay, and append evidence-ordered transitions. Keep incomplete coverage from clearing confirmed findings.
- Add internal CLI inspection, execution, disposition, and guarded single-item requeue permissions. Attribute audited operations to the authenticated PostgreSQL identity. Use duplicate-first operator commands and preserve previous recovery history.
- Keep provider exports investigative. Payment and Ledger retain authority over evidence and financial effects. Apply parked reversals from already recorded confirmations through the existing guarded operations. Operator-triggered runs are the initial execution model.

## Capabilities

### New Capabilities

- `payment-reconciliation` covers simulator exports, deterministic comparison and replay, findings, and explicit operator handling of payment recovery handoffs.

### Modified Capabilities

The [payment recovery](../../../specs/payment-recovery/spec.md), [simulator integration](../../../specs/simulated-provider-integration/spec.md), and [settlement and reversal](../../../specs/payment-settlement-and-reversals/spec.md) contracts supply the existing evidence, hold, and financial boundaries. The new operator capability acts on parked work through an explicit guard and preserves the existing worker's automatic behavior and the Phase 5.5 diagnostics boundary.

## Impact

- Reconciliation owns historical inputs, checkpoints, findings, and operator audit. Payment owns dispatch facts, committed evidence, and recovery work. Ledger owns holds, projections, and sealed journals.
- Add a forward Flyway migration, scoped PostgreSQL grants, an export-only simulator credential, and an internal CLI surface. Configure bounds for the export and import. Retain FinOps records without automatic expiry.
- Automatic scheduling, provider-state recovery across simulator restarts, reversal export, and automated financial corrections are outside Phase 6.1.
- Obtain explicit human design approval before implementation. Review verified acceptance and architecture evidence before spec sync and archive. [Approval gates](../../../../AGENTS.md#openspec-approval-gates)

## Architecture documentation impact

- Update [system context](../../../../docs/architecture.md#system-context), [module ownership](../../../../docs/architecture.md#module-ownership-and-allowed-directions), and [PostgreSQL relationships](../../../../docs/architecture.md#postgresql-relationships). Derive the new connections and ownership from the simulator export, runtime grants, Modulith checks, and reconciliation migration. Compare with the [existing simulator routes](../../../../src/main/kotlin/com/finops/payment/internal/provider/SimulatorServer.kt) and [V17 recovery schema](../../../../src/main/resources/db/migration/V17__payment_recovery.sql).
- Extend [payment recovery](../../../../docs/architecture-workflows.md#payment-outcome-recovery) with the audited handoff. Add a reconciliation workflow for snapshot capture, resume, replay, and operator actions. Verify it against HTTP and PostgreSQL failure tests and the [existing recovery worker](../../../../src/main/kotlin/com/finops/payment/internal/recovery/PaymentRecoveryWorker.kt).
- Record the approved design in a new ADR, link the relevant ADRs, and update the [phase runbook](../../../../docs/phases/6.1.md), [financial invariants](../../../../docs/financial-invariants.md), [progress](../../../../docs/implementation-progress.md), and learning record during implementation. Render affected diagrams and verify local links before archive.
