# Phase 6.2 — Risk Assessment

## Why

Internal transfers and outbound payment reservations already protect account eligibility and available funds. Phase 6.2 adds a separate admission limit that holds across both paths, including concurrent requests from different accounts owned by the same customer. [Phase 6.2 roadmap](../../../../docs/phases/6.2.md) · [Transfer transaction](../../../../src/main/kotlin/com/finops/transfer/TransferService.kt) · [Reservations ADR](../../../../docs/adr/0017-balance-reservations.md)

## What Changes

- Apply one configurable per-transaction cap per currency and one daily budget per initiating customer and currency across new transfers and outbound payment reservations.
- Use PostgreSQL admission time after financial and shared budget locks. Commit the operation, immutable charge, and usage increment together. Reject activated writes lacking a matching verified charge, including permitted SQL writes.
- Count gross authorized activity. Keep committed charges after cancellation, confirmed provider rejection, and reversal. Charge zero for rejected or rolled-back attempts and for later settlement, recovery, or exact replay.
- Add a separate authenticated HTTP risk simulator with deterministic synthetic rules. Require a short-lived HMAC-SHA-256 approval bound to the exact command and verified in PostgreSQL. Separate signing material, runtime privileges, policy administration, and key management.
- Distinguish policy denial from retryable risk unavailability. Preserve authorized exact replays through simulator failure, policy changes, and key revocation. Count approval expiry toward the existing three-attempt budget and refresh only after confirmed rollback and JDBC cleanup.
- Audit live policy versions and key changes. Preserve original charge terms and policy version. Activate at a coordinated UTC day boundary after pausing and draining new authorizations. Keep enforcement active during operational rollback.

## Capabilities

### New Capabilities

- `risk-assessment` defines the new authorization gate, provider approval contract, shared durable usage, replay and retry behavior, and activation.

### Modified Capabilities

The new gate applies to first authorization after cutover. The established transfer replay, reservation, settlement, and recovery contracts continue to govern their existing identities and financial effects. [Transfer idempotency](../../../specs/transfer-idempotency/spec.md) · [Balance reservations](../../../specs/balance-reservations/spec.md) · [Settlement and reversals](../../../specs/payment-settlement-and-reversals/spec.md) · [Payment recovery](../../../specs/payment-recovery/spec.md)

## Impact

- Risk owns the admission policy, daily usage, charge evidence, and simulator decision contract. Transfer and Payment own their initiating commands. Ledger remains authoritative for holds, balance projections, and sealed postings.
- Apply forward migrations and restricted grants for activation, admission, live policy updates, and verifier keys. The pinned development PostgreSQL environment must support the `pgcrypto` HMAC primitive.
- Preserve the existing transfer HTTP activation gate and internal payment API boundaries. Initial scope covers the shared per-currency policy, with customer overrides and real providers deferred.
- Require explicit human design approval before implementation and acceptance review before spec sync and archive. [Approval gates](../../../../AGENTS.md#openspec-approval-gates)

## Architecture documentation impact

- Update [system context](../../../../docs/architecture.md#system-context), [module ownership](../../../../docs/architecture.md#module-ownership-and-allowed-directions), [write paths](../../../../docs/architecture.md#write-and-recovery-paths), and [PostgreSQL relationships](../../../../docs/architecture.md#postgresql-relationships) from the implemented simulator, Modulith boundaries, charge and policy schema, and grants.
- Update the [transfer creation and replay](../../../../docs/architecture-workflows.md#transfer-creation-and-replay) and [payment reservation and cancellation](../../../../docs/architecture-workflows.md#payment-reservation-and-cancellation) diagrams. Add a shared admission and approval-refresh workflow. Verify lock order, financial rollback, and existing-effect bypass against the actual code and barrier tests. [Transfer concurrency ADR](../../../../docs/adr/0010-postgresql-transfer-concurrency.md) · [Reservation boundary](../../../../src/main/kotlin/com/finops/payment/PaymentService.kt)
- Record an ADR, scoped financial invariants, the activation runbook, implementation evidence, and learning material during implementation. Render affected diagrams and verify local links before archive. [Financial invariants](../../../../docs/financial-invariants.md) · [Architecture documentation review](../../../../docs/openspec-workflow.md#architecture-documentation-review)
