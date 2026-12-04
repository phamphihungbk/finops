# ADR 0019 — Payment settlement and reversals

Accepted after explicit Phase 5.4 design approval. Archive approval was received on 2026-12-04. See the [OpenSpec design](../../openspec/changes/archive/2026-12-04-phase-5-4-settlement-and-payment-reversals/design.md).

## Accounting and state

Use exact full-amount EUR settlement. Debit the original customer liability and credit existing EUR simulation cash. Success, the consumed hold, and the sealed journal share one commit. Confirmed rejection commits the matching released hold and terminal rejection without a journal. A blocked Account preserves its status and does not obstruct these applications.

A separate, immutable provider confirmation authorizes one reversal of a settled payment. Its UUID is globally unique and bound to the original provider request, instance, and exact settled terms. The read-only lookup uses the original authenticated pin. Reversal appends the exact inverse, reaches terminal `REVERSED`, and preserves the original settlement and consumed hold. A range failure rolls back the inverse without discarding its confirmation. [V16](../../src/main/resources/db/migration/V16__payment_settlement_and_reversals.sql)

## Transactions and privileges

Trusted internal apply verifies the stored evidence, checks the prior result before the expected version, and locks Account, sorted Ledger balances, then Payment. Commit checks reject unmatched lifecycle, hold, and journal writes, including permitted SQL. Explicit execute grants govern the runtime. Three-attempt retry requires a deadlock or serialization abort with confirmed rollback and completed JDBC cleanup. Unknown commit outcomes are surfaced so that a later exact invocation can discover the result. [Runtime grants](../../scripts/grant-payment-settlement-runtime.sql) · [Retry ADR](0010-postgresql-transfer-concurrency.md)

## Rollout

Apply V16 with the feature disabled, roll out compatible readers, then grant and enable the new application operations. Keep known provider outcomes and their holds untouched during migration. Operational rollback disables new apply and retains compatible readers and durable financial records. [Phase 5.4 runbook](../phases/5.4.md#activation-and-rollback)

[ADR 0020](0020-payment-outcome-recovery.md) records the durable outcome and reversal recovery boundary.

[ADR 0021](0021-payment-reconciliation.md) records the reconciliation evidence and operator boundary.

## Related decision

[ADR 0022](0022-risk-assessment.md) records how shared risk admission extends first authorization for transfers and payment reservations.
