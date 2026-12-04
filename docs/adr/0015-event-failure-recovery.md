# ADR 0015 — Event failure recovery

The user approved the [Phase 4.3 design](../../openspec/changes/archive/2026-12-03-phase-4-3-event-failure-recovery/design.md) for implementation and approved archive on 2026-12-03. [ADR 0013](0013-transactional-outbox.md) governs financial event creation and [ADR 0014](0014-kafka-transfer-event-delivery.md) governs Kafka trust and the consumer effect.

## Publisher

A guarded claim spends an attempt and persists its jittered next eligible time before sending. A crash leaves the count and deadline committed. Reclaim requires lease expiry and retry eligibility. A missing topic or authorization failure pauses publication for correction. Broker outage and uncertain outcomes leave the immutable event recoverable and use slow probes after the burst. A current unexpired claim may park a confirmed event-specific failure. An authorized release audits the prior count and reason and starts a fresh burst under the existing deadlines.

## Consumer

A retry delays only its assigned partition. Retry state is local to the assignment and a new owner may start a fresh burst. PostgreSQL commits the consumer effect or durable quarantine before a synchronous source-offset commit. Matching source identity and original bytes allow safe reuse after a crash. A known offset gap, mismatched quarantine evidence, or dependency failure holds the offset.

## Operator boundary

The CLI uses separate replay, release, and diagnostic permissions. PostgreSQL derives audit attribution from the login identity. Replay uses a per-entry session guard so a disconnected attempt cannot still commit. It reuses the consumer effect, with resolution and successful audit in the same commit, and leaves live offsets unchanged. Quarantine and replay audit have no automatic expiry. Routine diagnostics exclude raw payloads.

[ADR 0021](0021-payment-reconciliation.md) records the reconciliation evidence and operator boundary.

[ADR 0023](0023-notifications.md) adds an independent Notifications consumer that shares the Kotlin delivery mechanics and retains its own effect, quarantine, and replay authority.
