# Phase 4.3 — Event failure recovery

## Why

Phase 4.2 proved at-least-once delivery with a deduplicated PostgreSQL effect. A single record failure currently stops the listener, and the publisher recovers through lease expiry without a durable retry schedule. [Phase 4.3](../../../../docs/phases/4.3.md) adds isolated recovery and audited operator actions. [Phase 4.2 evidence](../../../../docs/phases/4.2.md#acceptance-evidence-map)

## What Changes

- Retry recognized transient consumer failures in the affected partition with a bounded burst, then slower probes. Keep healthy partitions moving and leave offsets blocked on dependency failures or known offset gaps.
- Quarantine permanent record failures in consumer-owned PostgreSQL. Advance only after quarantine commits. Reuse an existing entry only when the original key and value match under the same source identity.
- Persist publication attempts and retry eligibility across workers. Recover unacknowledged sends only after lease expiry and the retry delay. Park confirmed event-specific failures and support audited single-event release through the existing claim path.
- Add an internal operator CLI for single-entry replay, single-event release, and read-only diagnostics. Use distinct permissions and authenticated audit attribution. Keep live offsets outside replay and leave offset resets to broker administration.
- Expose backlog and recovery metrics through Actuator. Retain quarantine and replay audits without automatic expiry and restrict raw payload access.

## Capabilities

### New Capabilities

None. Recovery extends the two existing delivery capabilities.

### Modified Capabilities

- `transfer-event-delivery` adds partition isolation, durable quarantine, controlled replay, and evidence for offset advancement.
- `transactional-outbox` adds durable attempt scheduling, fenced parking, and release. A claim requires both lease expiry and retry eligibility after a previous attempt.

## Impact

Outbox worker operations, Kafka listener recovery, consumer-owned persistence, database grants, operator tooling, and Actuator are affected. The financial write path still commits the transfer and original immutable event together. Replay preserves the deduplicated consumer effect and does not read or modify authoritative financial tables. Kafka stays opt-in and Compose stays broker-free. [Financial invariants](../../../../docs/financial-invariants.md#phase-41-outbox-guarantee) · [ADR 0003](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md)

## Architecture documentation impact

Update the system context, module boundaries, write and recovery paths, and PostgreSQL relationship diagrams in [architecture](../../../../docs/architecture.md). Extend the claim lifecycle and publish/consume diagrams in [architecture workflows](../../../../docs/architecture-workflows.md#outbox-claim-lifecycle) to show retry eligibility, partition quarantine, and separate replay and release paths. Verify against the final worker and listener wiring, migration and grants, operator CLI, and container tests. Update the [Kafka runbook](../../../../docs/kafka-runbook.md), add a recovery ADR linked from ADR 0013 and ADR 0014, and update phase evidence and progress. Preserve unrelated views and ADR decisions.

## Approval

The design requires explicit human approval before implementation under [AGENTS.md](../../../../AGENTS.md#openspec-approval-gates). Spec synchronization and archive require a separate review after verification.
