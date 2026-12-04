# Phase 5.3 design — Simulated Provider Integration

## Context

[ADR 0016](../../../../docs/adr/0016-payment-domain-and-state-machine.md) fixes the provider request UUID, immutable provider-facing intent, revision rules, and ambiguous observation semantics. The [in-memory simulator](../../../../src/main/kotlin/com/finops/payment/internal/SimulatedPaymentProvider.kt) binds an ID before execution. [ADR 0017](../../../../docs/adr/0017-balance-reservations.md) and [V14](../../../../src/main/resources/db/migration/V14__balance_reservations.sql) enforce the matching active hold when submission starts. Today only fixtures can establish that state. [ADR 0003](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md) keeps provider I/O outside financial transactions.

## Goals / Non-Goals

**Goals**

- Prove that a confirmed committed start precedes every initial send and a confirmed attempt allocation precedes every retry.
- Exercise authenticated HTTP, process identity, deadlines, cancellation, and durable evidence with the actual application and PostgreSQL.
- Keep booked and available funds, active hold state, and authoritative financial history unchanged by dispatch and evidence recording.

**Non-Goals**

- Payment public HTTP routes, autonomous dispatch or polling, reclaiming a started invocation, and durable recovery.
- Production hold release after a provider rejection, settlement, clearing entries, or payment reversals.

## Decisions

### Admission and transaction boundaries

The internal submission entry point rejects an ambient JDBC transaction. A per-instance admission gate covers an entire invocation, including discovery, backoff, and evidence recording. A saturated invocation immediately returns a typed result. An admitted invocation verifies current caller ownership before disclosing a result or performing provider I/O. It can return `ALREADY_STARTED` for an already observed committed start without discovery. If another start races discovery, the guard remains authoritative.

Use a short Read Committed transaction for start. Resolve the immutable source, lock Account → Ledger balance → Payment, then check owner, state, expected version, current Account status and currency, and the matching active hold. Inspect state after acquiring the locks. Authorized repeat detection precedes version or active-status checks. Start commits the new lifecycle, pinned instance, attempt one, and version increment. Once committed, cancellation cannot win on that payment. Blocking leaves an unstarted reservation active and cancellable. A later block cannot undo a start that already committed. No HTTP call is made while the transaction is active or holds locks.

The same invocation alone can request another attempt. Give the start winner an opaque invocation fence and verify it with the pinned instance and attempt sequence on the guarded allocation path. The fence grants no right to resume after a process restart and is never returned on a repeated start. Count each allocation before HTTP. A rolled-back or uncertain commit cannot authorize I/O. A durable attempt is evidence of allocation, with no inference about whether the provider received it. Guard direct writes with the existing non-owning runtime role model and apply a forward migration. Reuse existing financial lock and transaction conventions. Submission attempts and provider revisions are separate counters.

### Separate simulator and strict v1 wire contract

Run a separate simulator HTTP process with a fresh process UUID generated on startup and bindings held in memory. An enabled FinOps instance uses an explicitly configured origin and an environment-supplied credential. Authenticate all three operations. Proposed wire details for review are a bearer credential and the following routes, with the same versioned schema on success and structured errors for documented failures.

| Operation | Proposed wire shape |
| --- | --- |
| Discover | `GET /v1/identity` returns the process UUID |
| Submit | `POST /v1/operations/{requestId}` with `X-Simulator-Instance-Id` and `beneficiaryReference`, `amountMinor`, and `currency` |
| Status | `GET /v1/operations/{requestId}` with `X-Simulator-Instance-Id`, returning a snapshot or a distinct no-execution result |

Pin the discovered identity before start. Every submit and lookup checks the header on the same process that handles the request and before it accesses the binding or executes. Separate preflight identity checks on retries would leave a race if the process changed before the request. Start discovery failure leaves the payment reserved. After start, an instance mismatch stops the invocation. There is no repinning or reliance on an empty replacement process to infer the previous result.

Keep the provider UUID, beneficiary, exact integer minor units, currency, outcome, and positive revision in each snapshot. Reject unknown, duplicate, missing, malformed, out-of-range, or semantically inconsistent fields. Validate the echoed intent before handing off evidence. Stable request binding, duplicate snapshots, and explicit advancement semantics carry forward from the simulator core. Status only reads. Integration tests exercise adapter lookup without wiring it into application recovery. A newly executed normal simulation can default to `PENDING`. Synthetic outcomes, barriers, and advancement controls belong to test fixtures and are absent from the normal process. Disable credential forwarding by keeping redirects off and require protected transport for non-local connections. Keep request body, credential, and raw response out of logs.

### Bounded and cancellable I/O

Use one monotonic deadline from admission with the defaults in the [delta](specs/simulated-provider-integration/spec.md). Identity, preparation, earlier attempts, and backoff consume elapsed time. Check cancellation and remaining time before each preparation step and again after commit before handoff. Carry the remaining budget into HTTP, including response reading and validation. Deadline or cancellation while a database commit is in flight cannot undo it. On return, recheck whether HTTP is still permitted. Keep each JDBC transaction short and thread-bound. Prefer a cancellable HTTP call with the existing Java 21 platform, keeping production coroutine dependencies optional rather than required for one bounded request at a time.

Retry only transport failures, per-attempt timeouts, and HTTP `502`, `503`, or `504`. Each retry follows bounded jitter, uses the same pin and intent, and requires a committed next attempt number. A valid snapshot ends the send loop, including `PENDING`. Configuration errors, authentication failures, intent conflicts, malformed or mismatched snapshots, and instance mismatch stop the loop. Never reset earlier ambiguity on a later failure. Cancellation after HTTP handoff is an observation about local waiting. It cannot prove the provider stopped. It cancels further sends, captures ambiguity when no validated response has arrived, and releases the permit when the invocation exits. Where a stop is known to precede handoff, report that attempt as unsent. Put only bounded, sanitized outcome values in telemetry.

### Record evidence using the current locked version

Open a separate short transaction after HTTP, with a timeout independent of the send deadline. Acquire Payment, read its current version under lock, and apply the existing compare-and-set and provider revision rules. This preserves a valid newer snapshot if the local version moved during I/O. An exact duplicate stays a no-op. An ambiguity references an attempt actually allocated for this Payment. It leaves the latest confirmed revision and outcome intact. Even on caller cancellation, make a bounded local recording attempt for an in-flight ambiguity or a response already accepted. A failed or uncertain evidence write ends the invocation. It does not authorize another send even if the earlier HTTP failure would ordinarily be retryable. Give the caller a typed storage or uncertainty outcome.

Reserve and cancel affect availability. The submission path changes neither the hold nor availability. FinOps never substitutes a provider snapshot for a sealed balanced journal. Phase 5.4 binds confirmed results to their financial effect. Phase 5.5 can use the durable start and attempt metadata for recovery.

### Verification and decision record

Use a real isolated simulator process, a real HTTP client, and PostgreSQL Testcontainers. Coordinate races and network fault windows with barriers and separate database sessions. Verify committed attempt facts, absence of an active transaction and locks during HTTP, one winning start, one provider execution under same-instance retry, and rejection before binding on a replacement process. Use deterministic clock or delay controls for boundary conditions and real HTTP tests for stalled responses and interruption. Verify authentication, JSON rejection, role grants, forward upgrade, and unchanged holds and financial state independently.

Record the accepted boundaries in a new Phase 5.3 ADR linked from ADRs 0003, 0016, and 0017. Update only the architecture sections and diagrams named in the proposal. Cover thread-bound JDBC, cancellation limits, process identity, and unresolved provider effects in the learning walkthrough. Keep learner evidence pending.

## Risks / Trade-offs

- A committed start can remain unresolved even if FinOps stopped before sending. Only Phase 5.5 can take ownership of recovery. The hold stays active.
- Simulator identity fences a restart but provides no durable provider operation store. A replacement process cannot report the fate of operations handled by its predecessor.
- The limit is per FinOps instance. Adding instances increases aggregate simulator traffic. One PostgreSQL start winner still governs each payment.
- An evidence transaction can fail after a valid response. Surface the failure and preserve the attempt. The caller must not infer that the provider rejected the payment.

## Migration Plan

1. Apply a forward migration and least-privilege grants for guarded start, attempt allocation, and evidence validation. Preserve existing intent, hold, and provider evidence. Test the upgrade from ordinary V14 data and adapt isolated submitted-payment fixtures to the new metadata shape. Detect unexpected pre-existing submitted data and require explicit resolution before activation.
2. Start the simulator separately. Keep the existing default stack working with integration disabled and verify startup configuration before explicit activation.
3. On rollback, disable new submissions and drain live invocations within their bounds. Preserve committed starts, attempts, evidence, and holds. Resume only with a compatible configuration and deployment that honors those records.
