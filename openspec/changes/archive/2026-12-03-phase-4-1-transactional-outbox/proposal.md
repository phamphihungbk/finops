# Phase 4.1 — Transactional Outbox

**Status** — Implementation approved on 2026-12-03. Archive approved on 2026-12-03.

## Why

Phase 3.8 verified that transfers, journals, balance projections, and replay bindings commit atomically on PostgreSQL. [Phase 4.1](../../../../docs/phases/4.1.md) adds a durable completion event to that commit so later delivery can recover without repeating the financial write.

## What Changes

- Record exactly one minimal `TransferCompleted` v1 event with each new internal transfer. PostgreSQL enforces the reciprocal transfer and event link, including for permitted SQL writes. Existing transfers receive no backfill and cannot acquire a completion event later.
- Add bounded, concurrent PostgreSQL claims and token-fenced acknowledgments. Expiry is the sole recovery path for abandoned claims. Retain acknowledged events.
- Use explicit integration-test workers. Production polling, Kafka, consumer processing, cleanup, and replay belong to later work. Funding and reversal events are deferred.
- **BREAKING for transfer writers:** The migration requires the expected event ID and a matching event for every new transfer. Pause and drain transfer writes before applying the migration and grants. Resume only on the outbox-capable version.

## Capabilities

### New Capabilities

- `transactional-outbox` defines atomic completion-event recording, claim and lease recovery, acknowledgment, and the database permission boundary.

### Modified Capabilities

Existing capability contracts continue to apply.

## Impact

The change affects the Transfer write path, adds the Outbox module, and extends the PostgreSQL schema, runtime grants, and integration tests. No HTTP contract or dependency additions are expected. The design extends the [financial atomicity invariant](../../../../docs/financial-invariants.md#enforcement) and implements the event-recording portion of [ADR 0003](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md). Explicit [design approval](../../../../AGENTS.md#openspec-approval-gates) is required before implementation. Spec sync and archive require a separate approval after verification.
