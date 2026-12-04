# ADR 0023 — Notifications

Accepted following explicit Phase 6.3 design approval. Archive approval was received on 2026-12-04. See the [OpenSpec design](../../openspec/changes/archive/2026-12-04-phase-6-3-notifications/design.md).

## Independent simulated effect

Read strict `TransferCompleted` v1 from the existing transfer event topic in an independent Notifications group with a separate Kafka identity and PostgreSQL pool. The event alone supplies the effect. The simulated notification has no recipient or send step. PostgreSQL commits its event ID, unique transfer ID, occurrence time, and recording time with its receipt. An exact logical duplicate keeps the original row. Both event identity conflicts preserve existing effects and quarantine the original record.

## Delivery and replay

Share the Kotlin codec, listener, assignment handling, partition retry, and shutdown mechanics. Use guarded Notifications operations with separate live, replay, and diagnostic permissions. Commit each group offset after a successful effect or matching durable quarantine. Dependency failures, gaps, and quarantine byte mismatches block only the affected partition. A separately authorized CLI replay uses the original record. Resolution, effect or exact duplicate, and audit commit together while live offsets stay in place. Session ownership fences overlapping or disconnected attempts.

Apply the forward migration while Notifications is disabled. Start it with an explicit broker, topic, group, and credentials. Disable it independently and preserve state when rolling back. Start a missing offset at the earliest retained record. PostgreSQL retains the effect, receipt, quarantine, and audit independently of Kafka retention.

[Outbox](0013-transactional-outbox.md) · [Delivery](0014-kafka-transfer-event-delivery.md) · [Recovery](0015-event-failure-recovery.md) · [Runbook](../kafka-runbook.md#phase-63-notifications)
