# Phase 5.1 — Payment domain and state machine design

## Context

The approved financial boundaries separate Account ownership and lifecycle from Ledger posting and balances. Payment is a new orchestration module for outbound intent and provider knowledge. [AccountOwnership](../../../../src/main/kotlin/com/finops/account/AccountOwnership.kt) already exposes an owned currency lookup. [Money](../../../../src/main/kotlin/com/finops/shared/Money.kt) provides exact typed minor units. [ADR 0003](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md) requires later provider I/O outside financial transactions. [ADR 0006](../../../../docs/adr/0006-money-representation.md), [ADR 0008](../../../../docs/adr/0008-ledger-balance-projection.md), and [ADR 0010](../../../../docs/adr/0010-postgresql-transfer-concurrency.md) establish currency, journal authority, and lock ordering. The user approved this design for implementation on 2026-12-03.

## Goals / Non-Goals

Persist and guard the minimal intent and separate evidence fields needed by later payment phases. Demonstrate exact identity binding, revision handling, and response uncertainty through an in-memory deterministic simulator. Verify guarded writes and concurrent ordering against real PostgreSQL.

The scope excludes reservations, settlement or rejection effects, provider networking and dispatch, structured recipients, client-facing routes and replay keys, payment events, scheduled status queries, and provider restart recovery. Ledger and Account write semantics stay as defined in their existing ADRs.

## Decisions

### Ownership and immutable intent

Create a `payment` module that depends on Account's public ownership boundary and Shared Money. Use separate UUID-backed types for `PaymentId` and `ProviderRequestId`, allocated once for a successful intent creation. Store both IDs, initiating `CustomerId`, source `AccountId`, opaque beneficiary reference, exact minor units and currency, and creation time. Store `BIGINT` minor units and the matching currency code under existing EUR Account policy. Treat the beneficiary as exact text after nonblank validation. Do not normalize its spelling or expose it in routine logs.

The internal create entry point passes a trusted initiating customer to the existing ownership check. An owner may create an intent from a pending or blocked account. Use the same non-disclosing result for a missing or foreign-owned account. Verify the source and currency in the guarded insert and retain a source/currency foreign key. Keep provider request ID unique on the intent. Each accepted create call establishes a new local intent. An eventual client request idempotency contract is separate from the provider operation binding.

A valid intent authorizes no debit. Phase 5.2 will obtain the Account lock before checking Ledger availability and create holds under that protocol. Phase 5.4 will own the local completion transaction and its sealed postings. Payment will not acquire Ledger locks in this phase or use transfer replay records for provider identity.

### Lifecycle, provider snapshot, and local observation

Use distinct typed inputs for a matched provider snapshot and an ambiguous observation. The persisted control states for this slice are `CREATED` and `SUBMISSION_STARTED`. The create path produces only `CREATED`. Seed `SUBMISSION_STARTED` with a restricted test fixture so the normal runtime has no path to simulate a hold or start dispatch. Treat future settlement and hold-release transitions as later phase contracts, without a callable transition to bypass their financial prerequisites now.

Store provider outcome and revision as a pair. The complete matching snapshot can be reconstructed from those fields and the immutable intent. Record the latest ambiguous submission attempt number independently. Ambiguity carries no provider revision and does not erase confirmed evidence, even when it follows explicit pending or terminal evidence. A subsequent confirmed result is evidence, while the latest ambiguous observation is retained as a distinct historical fact. Local state remains `SUBMISSION_STARTED` until the later settlement or hold-release commit.

| Current evidence | Incoming input | Result |
| --- | --- | --- |
| None | Matching valid snapshot | Record its outcome and revision |
| Pending | Exact same snapshot and revision | `ALREADY_RECORDED` |
| Pending | Older snapshot | Stale evidence |
| Pending | Higher revision terminal snapshot | Record the terminal evidence |
| Pending | Changed outcome at the same revision or a reissued pending snapshot with a higher revision | Evidence conflict |
| Terminal | Exact same snapshot and revision | `ALREADY_RECORDED` |
| Terminal | Older pending evidence | Stale evidence |
| Terminal | Newer pending, changed evidence at the same revision, or any terminal reissue at a different revision | Evidence conflict |
| Any evidence | Valid timeout for a newer local attempt | Record the ambiguous observation only |
| Any evidence | Timeout repeats or arrives from an older local attempt | No-op |

The simulator starts provider revisions at one. Because its pending snapshot advances only to a terminal outcome, a higher revision that repeats pending is treated as a protocol conflict in this slice. Provider revisions and local submission attempt numbers are independent positive values. Production dispatch will own attempt numbering in Phase 5.3.

### Guarded writes and concurrency

Use the next forward Flyway migration and a read-restricted runtime role with execution permission on the guarded creation and transition operations. Revoke public function execution, scope definer privileges, use a fixed search path and qualified references, and deny direct mutation of immutable intent and evidence fields. Enforce row shape with database checks for valid states, positive amount, and evidence fields present together. A created row starts at version zero with no evidence or timeout history.

The transition operation has no network calls. Use one short Read Committed transaction and lock only the target payment row. Validate input shape, its local lifecycle, and snapshot identity against that row. Classify no-op and rejected evidence from the current durable record before considering a version conflict. An exact duplicate therefore returns `ALREADY_RECORDED` even when the expected version is stale. Require a version match only for an accepted mutation. Apply the mutation and version increment together and return the committed result. Update the modification timestamp only for the accepted write. On a racing valid write, the losing caller can reload and reevaluate the signal. Automated retry is outside this slice.

Keep the SQL operation authoritative for the write decision and for returned distinctions. Use Kotlin sealed inputs and results with exhaustive mappings and exact `Money` conversion. A repository-level conditional update with table privileges would need a separate guard to prevent direct runtime SQL from bypassing the legal transition. The guarded operation follows the enforced write boundary used by [ADR 0013](../../../../docs/adr/0013-transactional-outbox.md).

### Deterministic simulator

Use a process-local simulator with typed submission and lookup outcomes. Script each request explicitly and bind the provider request ID to canonical beneficiary, currency and exact minor units on receipt. Use typed exact equality across those fields. Preserve the binding even if the script times out before execution. Track binding and execution separately. A direct status lookup can report no executed operation when there is no snapshot. Treat this as simulator output for tests, not as approval for a production retry policy.

Serialize binding, first execution, and explicit advancement per request ID. A matching request with an existing operation returns its current snapshot without running a new execution or consuming a pending advancement step. An explicit simulator step can advance `Pending` to `Succeeded` or `Rejected` once. The two timeout scripts return the same ambiguous result. In the lost-response case, the simulator stores the provider snapshot before returning ambiguity. Drive timeouts and pending progression through test instructions without wall-clock sleeps. Leave networking and cancellation to Phase 5.3 and provider restart recovery to Phase 5.5.

## Risks / Trade-offs

- Provider success can precede local settlement. Carry the confirmed evidence and current lifecycle separately so downstream phases do not infer a posted journal from a provider response.
- Losing a write race can make a previously applicable signal stale or contradictory. Reevaluate against the locked or freshly read version before deciding the next action.
- Fixture-only submission state must not become an application path. Verify creation and SQL permissions under the intended runtime role.
- Simulator state resets with its process. Tests around durable payment restart reload PostgreSQL while simulator restart recovery stays deferred.

## Migration Plan

Apply a forward migration and restricted grants under the migration owner. Preserve existing Account, Ledger, Transfer, and Outbox rows and permissions. Deploy the internal intent and evidence slice with no payment HTTP or provider dispatch activation. For rollback, stop new Payment callers and retain committed payment rows and migration history. Verify upgrades from the previous schema and compare financial snapshots before and after the slice.

## Verification and ADR

Use deterministic simulator tests, a transition matrix, and PostgreSQL Testcontainers with independent sessions for conflict, concurrent version, rollback, and runtime privilege checks. Cover every scenario in the [delta](specs/payment-state-machine/spec.md). Recheck the module dependency and payment workflow diagrams against the resulting API, SQL, and fixtures. Propose a payment state machine ADR after implementation approval and keep previous financial ADRs in force.
