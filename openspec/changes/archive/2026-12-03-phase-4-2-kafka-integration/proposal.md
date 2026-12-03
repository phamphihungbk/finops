# Phase 4.2 — Kafka integration

**Status** — Implementation approved on 2026-12-03. Archive approval is pending.

## Why

[Phase 4.1](../../../../docs/phases/4.1.md) verified that a transfer and its completion event commit together and that PostgreSQL can recover expired claims. [Phase 4.2](../../../../docs/phases/4.2.md) delivers those events through Kafka and applies an idempotent PostgreSQL consumer effect across broker failures and rebalances.

## What Changes

- Publish the strict five-field `TransferCompleted` v1 envelope to one explicitly provisioned topic. Use `transferId` for Kafka partitioning and `eventId` for deduplication. Delivery follows partition log order.
- Claim one event at a time per application instance. Send outside database transactions. Acknowledge the PostgreSQL claim only after confirmed broker success. Failed or uncertain sends recover through lease expiry.
- Add a consumer-owned transfer-completion projection and separate receipt. Persist both atomically under a restricted PostgreSQL role. Exact duplicates succeed without further writes. Identity conflicts fail processing.
- Commit Kafka offsets synchronously after successful database processing. Stop the listener on failure and preserve the failed offset. Keep receipts and projections without a TTL.
- Use one default-off activation flag and separate authenticated publisher and consumer identities. Restrict topic writes to the approved publisher. Verify with real Kafka and PostgreSQL containers and provide an enabled-run runbook.

## Architecture documentation impact

Update the affected system-context, module dependency, and database relationship views in [architecture](../../../../docs/architecture.md). Add the Kafka topic and consumer-owned tables and show the separate consumer database role. Extend only the outbox workflow area in [architecture workflows](../../../../docs/architecture-workflows.md) with the publish and consume flow and the topic trust boundary. Verify these views against the final wiring, migration, grants, and integration tests. The existing [outbox ADR](../../../../docs/adr/0013-transactional-outbox.md) establishes the claim and acknowledgment boundary.

## Capabilities

### New Capabilities

- `transfer-event-delivery` defines Kafka publication, the v1 envelope and key, consumer deduplication and offset behavior, and the delivery security boundary.

### Modified Capabilities

Existing capability contracts continue to apply, including the [transactional outbox](../../../specs/transactional-outbox/spec.md).

## Impact

The change adds Kafka client and test dependencies, delivery configuration, and consumer-owned PostgreSQL storage and grants. Transfer and Ledger keep the financial write and replay contracts defined in [ADR 0003](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md) and the [financial invariants](../../../../docs/financial-invariants.md). Default local development remains broker-free. [Phase 4.3](../../../../docs/phases/4.3.md) owns partition-level recovery, backoff, dead letters, and controlled replay. [Phase 6.3](../../../../docs/phases/6.3.md) owns notifications. Explicit [design approval](../../../../AGENTS.md#openspec-approval-gates) is required before implementation and a separate approval is required before archive.
