# Phase 5.2 — Balance Reservations

## Why

[Phase 5.1](../../../../docs/phases/5.1.md) persists an immutable payment intent, but creating an intent sets aside no funds. Before [provider dispatch](../../../../docs/phases/5.3.md) can start, [Phase 5.2](../../../../docs/phases/5.2.md) must reserve the payment amount against concurrent debits while preserving the Ledger's booked balance and sealed history.

## What Changes

- Add internal owner-authorized reserve and cancel operations. Reserve commits a full hold together with `RESERVED`. Pre-submission cancellation commits release together with terminal `CANCELLED`. Exact retries succeed before the version check once ownership is verified. A state change requires a matching version.
- Give Ledger ownership of holds and available funds. Derive availability from booked balance less active holds for balance reads, new transfers, and new reversals. Keep Payment responsible for lifecycle, intent, and release authority.
- Make PostgreSQL reject mismatched hold and payment states and any debit that leaves booked funds below active holds, including writes through permitted SQL. Coordinate financial writers with the shared lock order and bounded retries after confirmed rollback.
- Keep holds active through pending or ambiguous provider outcomes, with explicit release and no automatic expiry. Reserve and cancel stay internal. Verify atomic hold consumption with an isolated PostgreSQL fixture. Production dispatch belongs to Phase 5.3. Production consumption, confirmed-rejection release after submission, and clearing entries belong to Phase 5.4.

## Capabilities

### New Capabilities

- `balance-reservations` defines durable payment holds, hold-aware balances and debits, cancellation, consumption integrity, transaction retry, and activation.

### Modified Capabilities

The existing [payment state machine](../../../specs/payment-state-machine/spec.md) defines creation and evidence boundaries. [Financial concurrency](../../../specs/financial-concurrency/spec.md) and [transfer reversals](../../../specs/transfer-reversals/spec.md) already require safe financial writes and current available funds. The new capability defines what a hold changes while retaining those contracts.

## Impact

- Payment gains a dependency on Ledger's public API. Ledger owns storage, aggregation, and the database protection for booked funds. Account supplies locked owner, currency, and status facts.
- A forward Flyway migration and grants change payment transitions, financial invariants, and runtime privileges. Rollout pauses and drains financial writes and resumes only when all serving instances are hold-aware. Existing balance response fields retain their shape. The available amount reflects committed holds.
- This change requires explicit approval of the named design before implementation and a separate review before spec sync or archive. [Approval gates](../../../../AGENTS.md#openspec-approval-gates)

## Architecture documentation impact

- Update [module ownership and allowed directions](../../../../docs/architecture.md#module-ownership-and-allowed-directions) and its dependency diagram for Ledger hold ownership and Payment → Ledger. Verify against the public APIs and the Modulith dependency test.
- Update the [PostgreSQL relationships](../../../../docs/architecture.md#postgresql-relationships) diagram and write-path notes for the hold, payment, liability, and sealed journal linkage. Verify against the migration and restricted-role checks.
- Extend [architecture workflows](../../../../docs/architecture-workflows.md#payment-intent-and-provider-evidence) with reserve and cancel, and annotate transfer and reversal funds checks. Verify against the transaction entry points and PostgreSQL race tests. Preserve the existing provider evidence sequence and the unrelated system topology.
- Record the reservation decisions in an ADR and link it from the relevant transaction, balance, and payment ADRs. Update the phase and progress records and add learning material. Recheck affected diagrams and local links at review.
