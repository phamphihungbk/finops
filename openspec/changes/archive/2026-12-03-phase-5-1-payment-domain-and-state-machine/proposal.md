# Phase 5.1 — Payment domain and state machine

## Why

FinOps needs a durable outbound payment intent and an explicit evidence contract before it can reserve funds or call a provider. The [Phase 5.1 specification](../../../../docs/phases/5.1.md) requires typed identities, legal transitions, and deterministic simulation. [ADR 0003](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md) establishes the later boundary between the provider call and the financial commit.

## What Changes

- Persist a minimal payment intent with a `PaymentId`, separately generated `ProviderRequestId`, initiating customer, source account, opaque beneficiary reference, and exact positive amount. Check ownership and currency when creating the intent. Check active status and available funds under lock when Phase 5.2 reserves funds.
- Keep local lifecycle, confirmed provider evidence, and the latest ambiguous submission observation distinct. A confirmed provider result leaves the payment at `SUBMISSION_STARTED` until settlement or hold release commits in a later phase.
- Enforce legal transitions and expected versions through a guarded PostgreSQL operation. Deny direct payment row updates to runtime roles. Distinguish exact duplicates, stale evidence, contradictory results, and version conflicts without mutating durable state on those outcomes.
- Provide a deterministic in-memory simulator with stable intent binding, explicit advancement of pending operations, monotonically increasing provider revisions, and the same ambiguous observation for timeout before execution and response lost after execution.

## Capabilities

### New Capabilities

- `payment-state-machine` defines durable intent, guarded transitions, provider evidence and observations, and deterministic simulated provider behavior.

### Modified Capabilities

None. Account ownership, financial concurrency, transfer replay, Ledger posting, and existing event delivery contracts stay in force.

## Impact

Introduce a Payment module, its PostgreSQL schema and guarded runtime grants, and an in-process simulator. Payment reuses Account ownership and exact `Money`. Ledger remains authoritative for booked balances. The runtime entry point creates intents. Provider dispatch, reservations, hold expiry and release, settlement and reversals, provider restart recovery, customer API routes, and new payment events belong to later work. [Financial invariants](../../../../docs/financial-invariants.md) · [External payments roadmap](../../../../docs/phases/5.md)

## Architecture documentation impact

Update the module dependency view, write and recovery paths, and database relationships in [architecture](../../../../docs/architecture.md). Add a payment intent and evidence view to [architecture workflows](../../../../docs/architecture-workflows.md) that shows the internal entry point and the simulator boundary exercised by tests. Verify those views against the Payment API, migration and grants, state transition tests, and simulator tests. Record a payment state machine ADR linked from ADR 0003, update phase evidence and progress, and preserve unrelated views and decisions.

## Approval

Phase 5.1 changes durable financial state and module boundaries. Implementation requires explicit design approval. Spec sync and archive require a separate review after verification. [AGENTS.md](../../../../AGENTS.md#openspec-approval-gates)
