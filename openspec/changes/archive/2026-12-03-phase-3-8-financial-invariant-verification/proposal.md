# Phase 3.8 — Financial invariant verification

**Status** — Implementation approved on 2026-12-03. Archive approved on 2026-12-03. See the [design](design.md).

## Why

Funding and transfers already have separate generated-history tests. Reversals have focused PostgreSQL tests for exact inverse postings, competing debits, replay, and post-seal rollback. Those checks leave a gap across mixed histories that exercise these paths together. [Phase 3.8](../../../../docs/phases/3.8.md) closes that gap before Phase 4.

## What Changes

- Add seeded PostgreSQL histories that interleave funding, transfers, reversals, rejections, and retries.
- Compare a command-driven reference model and an independent reconstruction from raw sealed postings with committed journals, operation rows, and balance projections, including shared cash.
- Add a small set of barrier-controlled schedules for competing operations and a mixed-history failure case around journal writes. Record the seed, command trace, or synchronization trace needed to reproduce a failure.
- Keep existing focused tests as regressions. Use the existing EUR-only account paths and existing financial semantics.

## Capabilities

### New Capabilities

- `financial-invariant-verification` defines repeatable cross-operation acceptance evidence for conservation, balanced journals, no overdraft, atomicity, uniqueness, and projection consistency.

### Modified Capabilities

Existing capability contracts continue to apply.

## Impact

Test fixtures, PostgreSQL integration tests, and Phase 3.8 evidence and learning documentation. No production code, API, migration, or dependency changes are proposed. This phase verifies the [financial invariants](../../../../docs/financial-invariants.md) for existing funding, transfer, and reversal operations. Outbox, payments, reservations, and new currencies for customer accounts are outside this change.
