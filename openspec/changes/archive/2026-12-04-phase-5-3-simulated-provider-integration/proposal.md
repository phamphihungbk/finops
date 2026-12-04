# Phase 5.3 — Simulated Provider Integration

## Why

[Phase 5.2](../../../../docs/phases/5.2.md) protects payment funds with a durable hold. [Phase 5.3](../../../../docs/phases/5.3.md) needs a real HTTP boundary where FinOps can submit the reserved intent, handle uncertain responses, and preserve the hold until a financial outcome can be applied.

## What Changes

- Add internal, owner-authorized submission. Discover and pin the simulator instance, then commit a guarded start and the first attempt against a matching active hold. Cancel and block races resolve under the existing financial lock order. Only the invocation that confirms the start commit can send.
- Run an authenticated, separate simulator process. Define strict v1 identity, submit, and read-only status contracts. The simulator checks the pinned instance before binding a request ID or executing it. FinOps sends only provider-facing intent fields and keeps provider integration off by default.
- Bound concurrency, deadlines, cancellation, and retry. Allocate every send attempt before handing it to HTTP. Retries reuse the original request ID, intent, and pinned instance. Known pending responses stop sending.
- Record evidence in a separate short transaction under existing Payment revision rules. Holds remain active. Phase 5.4 owns settlement and confirmed-rejection release. Phase 5.5 owns application-level status polling and durable recovery.

## Capabilities

### New Capabilities

- `simulated-provider-integration` defines guarded dispatch, the authenticated HTTP contract, instance continuity, and recording observations after bounded I/O.

### Modified Capabilities

The [payment state machine](../../../specs/payment-state-machine/spec.md) governs intent and evidence. The [balance reservations](../../../specs/balance-reservations/spec.md) contract governs holds, cancellation, and the funds floor. Phase 5.3 extends those phase-specific contracts with submission and retains their financial guarantees.

## Impact

- Payment gains an internal submission coordinator, HTTP adapter, and guarded PostgreSQL writes for pinning and numbering attempts. The active hold and booked financial state stay unchanged. Applied migrations are preserved.
- An explicit activation flag, base URL, and environment-supplied credential govern integration. The default local stack can operate with no simulator. A read-only adapter supports verification against the pinned simulator, and no customer-facing Payment route is introduced.
- Explicit approval of the named design is required before implementation. Sync and archive require a separate review. [Approval gates](../../../../AGENTS.md#openspec-approval-gates)

## Architecture documentation impact

- Update [system context](../../../../docs/architecture.md#system-context) and its diagram for the opt-in simulator process and authenticated HTTP boundary. Verify against configuration and cross-process tests. Update the ownership notes for Payment's internal adapter and confirm module dependencies with Modulith.
- Update the Payment portion of [PostgreSQL relationships](../../../../docs/architecture.md#postgresql-relationships) for the pinned instance and attempt metadata, using the migration and role tests as evidence.
- Extend [payment intent and provider evidence](../../../../docs/architecture-workflows.md#payment-intent-and-provider-evidence) with the start, HTTP, and evidence boundaries. Update [reservation and cancellation](../../../../docs/architecture-workflows.md#payment-reservation-and-cancellation) where submission affects release authority. Use the actual race and fault-window tests as evidence.
- Record the approved design in a new ADR linked from the relevant transaction, evidence, and hold ADRs. Update phase progress and learning separately. Render affected diagrams and check local links before archive.
