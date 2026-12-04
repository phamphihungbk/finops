# ADR 0016 — Payment intent and provider evidence

Accepted after explicit Phase 5.1 design approval on 2026-12-03. Archive approval was received the same day. See the [OpenSpec design](../../openspec/changes/archive/2026-12-03-phase-5-1-payment-domain-and-state-machine/design.md) and [financial boundaries](0003-transaction-and-delivery-boundaries.md).

## Intent ownership

Payment owns an immutable source account, initiating customer, opaque beneficiary, exact Money, and separately allocated payment and provider request identifiers. Creation checks ownership and currency and works for a pending or blocked source account. Phase 5.2 checks active status and available funds under the established Account-then-Ledger lock order. Ledger stays authoritative for booked balance and sealed postings.

## Guarded observations

Phase 5.1 creates `CREATED` intents. A controlled test fixture can seed `SUBMISSION_STARTED`. The guarded PostgreSQL operation checks lifecycle, snapshot identity, revision and expected version under the Payment row lock. Match the request ID, beneficiary, currency and exact minor units. An exact duplicate returns `ALREADY_RECORDED` even with a stale expected version. A state-changing commit increments the version once. Stale and conflicting evidence leave the row unchanged. A terminal result reissued at any different revision conflicts.

The operation preserves provider evidence on timeout and retains only the latest ambiguous attempt. A later financial commit moves the local lifecycle beyond `SUBMISSION_STARTED`. Provider evidence alone leaves the local financial effect pending. The runtime can select and execute guarded functions and cannot directly mutate payment rows. [Migration](../../src/main/resources/db/migration/V13__payment_state_machine.sql) · [Grants](../../scripts/grant-payment-runtime.sql)

## Deterministic simulation

The simulator binds the provider request ID on receipt, before it executes the operation. Matching submissions reuse the provider operation. Lookups and retries return the same revision until an explicit step advances pending state. Both timeout scripts return the same ambiguous observation. The lost-response script first stores the provider outcome. Provider dispatch, network timeouts, and provider restart recovery belong to later slices.

[ADR 0017](0017-balance-reservations.md) applies these boundaries to payment reservation, cancellation, and hold-aware debits.

[ADR 0018](0018-simulated-provider-integration.md) applies these boundaries to authenticated HTTP submission and evidence recording.

[ADR 0019](0019-payment-settlement-and-reversals.md) applies these boundaries to settlement, rejection release, and confirmed reversals.
