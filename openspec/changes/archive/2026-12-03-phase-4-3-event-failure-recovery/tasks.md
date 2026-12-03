# Phase 4.3 tasks

Implementation requires explicit human approval of the [design](design.md). The [outbox delta](specs/transactional-outbox/spec.md) and [Kafka delivery delta](specs/transfer-event-delivery/spec.md) define acceptance.

## 1. Publication retry state and guarded release

- [x] 1.1 Add forward-only outbox retry metadata and guarded claim changes. Use PostgreSQL containers to verify one attempt per committed claim, bounded and disjoint claims, database-timed dual deadlines, crash before send, rollback, migration from existing financial history, and denial of legacy eligibility bypasses. Update the database relationship and claim lifecycle views against the migration and tests.
- [x] 1.2 Integrate configurable jittered publication bursts, slow probes, and shared configuration pause. Use real Kafka and PostgreSQL to force a missing topic, broker outage, uncertain send, crash after broker acceptance, worker restart or replacement, and an acknowledgment after expiry. Verify unchanged event identity, no premature acknowledgment, and eventual consumer deduplication. Use controlled clock intervals or explicit barriers to assert the two eligibility boundaries independently.
- [x] 1.3 Add fenced parking and guarded release of one parked unpublished event. Verify current and expired tokens, rejected unauthorized and concurrent releases, audit rollback, release after a fix, and a fresh three-attempt burst with preserved prior count and reason. Verify the normal publisher alone claims the original event. Document the publication states and operational boundaries in the runbook.

## 2. Partition scheduling and quarantine

- [x] 2.1 Preserve synchronous offset and assignment semantics while introducing per-assignment pause, seek, jittered timers, and configurable retry stages. With two partitions owned by one listener, inject transient, authorization, and unclassified failures and a known offset gap. Verify healthy-partition progress, no same-partition overtaking, fresh transaction after rollback, bounded burst and slower probes, no silent fallback, and revocation or shutdown cancellation. Move ownership during backoff and check the new owner's jittered first retry. Update the publish/consume workflow with the affected partition boundary.
- [x] 2.2 Add quarantine migration and guarded grants. Resolve broker cluster and topic identity and test identity change or unavailable metadata, exact nullable key and value preservation, source-byte mismatch, concurrent identical quarantine, fail-closed database errors, and denial of raw payload reads under general diagnostic or financial identities. Document the new schema relationships and permissions.
- [x] 2.3 Classify strict v1 failures and both identity conflicts. Use real Kafka and PostgreSQL to verify rollback of provisional receipts, automatic continuation after quarantine, crash before quarantine commit, and crash after quarantine commit before offset commit. Verify redelivery reuses matching quarantine without rerunning processing, preserves other effects, and advances only after durable handoff. Preserve the existing valid, exact-duplicate, offset-gap, and rebalance regressions. Update the runbook's quarantine and retention instructions.

## 3. Audited CLI and recovery observability

- [x] 3.1 Implement the one-entry replay transaction and ownership guard. Verify applied and exact-duplicate resolution, still-invalid or conflicting replay, `ALREADY_RESOLVED`, `REPLAY_IN_PROGRESS` with its independent audit, connection loss before commit, and response loss after commit. Use PostgreSQL barriers to prove a stale worker cannot commit after an interruption is recorded and that recovery alone never runs a replay. Run replay alongside live Kafka delivery and verify the live offsets remain unchanged and the two paths commit at most one consumer effect.
- [x] 3.2 Add the operator CLI for replay, release, and read-only diagnostics under separate permissions. Verify both cross-permission denials, forged audit identity and replacement payload rejection, durable attribution and audit reasons, no default HTTP/Kafka admin operation, and absence of an offset reset command. Verify a broker-free default startup. Document operator invocation, identity provisioning, permissions, and external offset-gap procedure and update the system context and module dependency views.
- [x] 3.3 Add Actuator measures for pending and parked events, oldest unpublished age, blocked partitions, and recovery outcomes. Verify CLI positions and retry deadlines against broker and database state, bounded metric labels, and redaction in logs, metrics, and routine diagnostics. Update the runbook with what backlog signals mean and which signals are local to the reporting instance.

## 4. Cross-boundary verification and review evidence

- [x] 4.1 Run the complete Gradle build, focused multi-partition failure schedules, and strict OpenSpec validation. Compare financial and consumer snapshots independently before and after the combined recovery paths. Record actual results, limitations, and the scenario evidence map in the phase and progress records.
- [x] 4.2 Record the recovery ADR linked from ADR 0013 and ADR 0014. Verify affected architecture prose, diagrams, and runbook against final code, permissions, tests, and rollout behavior. Render changed Mermaid views and check local links. Add the Phase 4.3 walkthrough, exercises, and unanswered knowledge check while keeping learner evidence pending.

## Acceptance coverage

| Delta scenarios | Tasks |
| --- | --- |
| Outbox claim bounds, contention, uncommitted exclusion, abandoned claim, acknowledgment fencing, historical broker-free scope, worker transaction and SQL grants | 1.1, 1.2, 1.3, 3.2, 4.1 |
| Publisher configuration, confirmed send, uncertain outcomes, pre-send crash, post-send crash, exhausted burst, shared config failure, valid or stale parking, authorized and competing release | 1.1, 1.2, 1.3 |
| Strict v1 publication and partition order, first consumer effect, exact duplicate, projection rollback, permission restrictions | 1.2, 2.1, 2.3, 3.1, 4.1 |
| Consumer retry, exhausted burst, assignment and shutdown behavior, known gap, unclassified block, commit ordering and rebalance | 2.1, 2.3, 3.2 |
| Durable quarantine, both identity conflicts, commit interruption, exact redelivery, identity or bytes mismatch | 2.2, 2.3 |
| Controlled replay successes, resolution, persistent failures, overlap, interruption, authorization and unchanged offsets | 3.1, 3.2 |
| Backlog metrics and non-mutating diagnostic views | 3.2, 3.3 |

## Archive review

The user approved archiving Phase 4.3 on 2026-12-03. All 11 implementation tasks were complete. The pre-archive clean build passed 179 tests, including 30 Kafka integration tests, with zero failures, errors, or skips. The [scenario evidence](../../../../docs/phases/4.3.md#scenario-traceability) maps all 45 delta scenarios to the Kafka 3.9.1 and PostgreSQL 17.12 checks.

The [system context, module boundaries, and database relationships](../../../../docs/architecture.md) match [retry metadata and release](../../../../src/main/resources/db/migration/V10__outbox_recovery.sql), [quarantine](../../../../src/main/resources/db/migration/V11__consumer_quarantine.sql), and [replay ownership](../../../../src/main/resources/db/migration/V12__operator_recovery.sql). The [recovery workflows](../../../../docs/architecture-workflows.md#outbox-claim-lifecycle) match the [publisher](../../../../src/main/kotlin/com/finops/outbox/internal/KafkaOutboxPublisher.kt), [partition timer](../../../../src/main/kotlin/com/finops/transfercompletion/internal/CompletionPartitionRecovery.kt), and [restricted operator grants](../../../../scripts/grant-event-recovery-operators.sql). All nine Mermaid views rendered and local links resolved. The runbook now describes partition blocking and durable quarantine. Production TLS, replication, and failover are outside the single-broker evidence.

The [transactional outbox](../../../specs/transactional-outbox/spec.md) and [transfer event delivery](../../../specs/transfer-event-delivery/spec.md) specs contain all 7 modified requirements, 6 added requirements, and 45 scenarios. Learner evidence remains pending.
