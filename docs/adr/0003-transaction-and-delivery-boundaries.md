# ADR 0003 — Financial transactions and external delivery

Status: Accepted for Phase 0. Phase 3.5 applies the concurrency policy for internal transfers in [ADR 0010](0010-postgresql-transfer-concurrency.md). Phases 4.1 and 5.5 define delivery and provider recovery details.

Use synchronous JDBC and Spring transaction management for financial writes. Begin with Read Committed and a shared locking protocol across debit, reservation, and eligibility-changing operations. Acquire affected accounts in a deterministic order, recheck guarded state after locking, and retry transient database aborts from a fresh transaction. Compare optimistic locking, conditional updates, and Serializable during Phase 3.5. Serializable can detect additional anomalies but still requires retry logic. Independent writers must preserve the same invariants regardless of isolation choice.

Commit journal, projection, and initiating operation state together. Add the event to that commit once the outbox exists. Direct broker sends would leave a failure window between database commit and message delivery. Send from a recoverable outbox and persist consumer deduplication with the effect.

Keep all external calls outside financial database transactions. A provider timeout leaves settlement uncertain. Persist payment intent and active holds before calling out, then apply confirmed outcomes in a new transaction. Resolve uncertainty with provider status and reconciliation. Use one stable provider key across attempts.

[ADR 0013](0013-transactional-outbox.md) applies this boundary to the transfer completion outbox and defines the PostgreSQL claim and acknowledgment rules.

[ADR 0014](0014-kafka-transfer-event-delivery.md) applies this boundary to Kafka publication and the atomic consumer receipt and projection.

[ADR 0016](0016-payment-domain-and-state-machine.md) applies the boundary to durable payment intent and separate provider evidence before the later reservation, dispatch, and settlement slices.

[ADR 0017](0017-balance-reservations.md) applies these boundaries to payment reservation, cancellation, and hold-aware debits.

[ADR 0018](0018-simulated-provider-integration.md) applies these boundaries to authenticated HTTP submission and evidence recording.

[ADR 0019](0019-payment-settlement-and-reversals.md) applies these boundaries to settlement, rejection release, and confirmed reversals.

[ADR 0020](0020-payment-outcome-recovery.md) records the durable outcome and reversal recovery boundary.

[ADR 0021](0021-payment-reconciliation.md) records the reconciliation evidence and operator boundary.

## Related decision

[ADR 0022](0022-risk-assessment.md) records how shared risk admission extends first authorization for transfers and payment reservations.
