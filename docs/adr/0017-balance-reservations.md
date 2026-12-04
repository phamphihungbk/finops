# ADR 0017 — Payment balance reservations

Accepted after explicit Phase 5.2 design approval on 2026-12-03. Archive approval was received on 2026-12-04. See the [design](../../openspec/changes/archive/2026-12-04-phase-5-2-balance-reservations/design.md) and [financial invariants](../financial-invariants.md#phase-52-hold-guarantees).

## Ownership and serialization

Ledger owns active, released, and consumed holds. Payment owns intent, lifecycle, and release authority. It uses Ledger’s public API. The internal reserve or cancel attempt owns a Read Committed transaction. The database takes Account, Ledger balance, and Payment locks before changing the hold. Reserve verifies current eligibility and funds under lock. A blocked Account still permits pre-submission cancellation. Exact retries are recognized after ownership verification and before expected version comparison. A committed change advances the version once.

The booked journal projection remains authoritative. The active-hold sum determines available funds for balance reads, transfers, and reversals. The journal seal independently rejects a customer debit whose resulting booked balance would fail to cover active holds. Only the migration owner and guarded operations can write holds. The deferred checks require matching payment and hold state when the transaction commits. A counter for reserved funds would add a second projection and repair path. See [V14](../../src/main/resources/db/migration/V14__balance_reservations.sql) and [runtime grants](../../scripts/grant-balance-reservations-runtime.sql).

## Lifecycle and failure

`CANCELLED` is terminal. A rejected reserve leaves the original intent available for reevaluation. No automatic expiry is scheduled. After submission, uncertainty retains the hold. Phase 5.4 owns confirmed-rejection release and production consumption with a matching booked debit. The Phase 5.2 consumption tests use a journal classification enabled only in an isolated PostgreSQL database.

Reserve and cancel retry at most three times in total. Only a confirmed rollback after a deadlock or serialization abort permits another attempt. The caller receives an uncertain outcome if commit cannot be confirmed. See [ADR 0010](0010-postgresql-transfer-concurrency.md).

## Cutover

Pause financial writes and drain in-flight transactions. Apply V14 and the reservation grants with the migration owner. Older readers must stop serving before holds can become active. Resume financial writes and permit reservations only after every serving instance is hold-aware. Inspect pre-existing submitted data before migration. Normal V13 runtime can only create intents. Preserve holds and schema guards if traffic must pause after activation, and recover forward with a compatible binary. [Phase 5.2 record](../phases/5.2.md)

[ADR 0018](0018-simulated-provider-integration.md) applies these boundaries to authenticated HTTP submission and evidence recording.

[ADR 0019](0019-payment-settlement-and-reversals.md) applies these boundaries to settlement, rejection release, and confirmed reversals.

[ADR 0020](0020-payment-outcome-recovery.md) records the durable outcome and reversal recovery boundary.

## Related decision

[ADR 0022](0022-risk-assessment.md) records how shared risk admission extends first authorization for transfers and payment reservations.
