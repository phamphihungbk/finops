# Phase 5.5 design — Ambiguous Outcomes and Recovery

## Context

[V15](../../../../src/main/resources/db/migration/V15__simulated_provider_submission.sql) allocates an attempt before HTTP and retains a pinned instance and hashed invocation fence. An allocated attempt does not prove that the request was sent. The [status adapter](../../../../src/main/kotlin/com/finops/payment/internal/provider/SimulatorHttpClient.kt) reads the original simulator state. A replacement has a new identity and no authority over the old instance's outcome. [V16](../../../../src/main/resources/db/migration/V16__payment_settlement_and_reversals.sql) supplies duplicate-first outcome and reversal operations with reciprocal hold and journal guards. [ADR 0003](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md) keeps HTTP outside financial database transactions.

## Goals / Non-Goals

**Goals**

- Recover a lost provider response when original pinned status is available, and apply committed financial evidence exactly once after a crash.
- Keep scheduling, attempts, and leases durable across worker restarts and multiple FinOps instances.
- Preserve active holds for unresolved payments and provide a durable reconciliation handoff.

**Non-Goals**

- Automated resubmission, provider repinning, reversal discovery or initiation, simulated provider restart persistence, and requeue or manual reconciliation resolution.

## Decisions

### Work records and the dispatch window

Keep a separate PostgreSQL work record uniquely identified by payment and kind, with one outcome record and at most one recorded reversal record. Store status, attempt count, next eligible time, lease expiry and token, last checked time, bounded reason, and completion correlation where applicable. Keep work and diagnostic metadata separate from Payment's version and financial state. Treat a repeated producer call as a no-op for existing work.

Create outcome work in the guarded start transaction and reversal work in the authenticated confirmation transaction. Record a PostgreSQL-timed dispatch window at start, using a conservative bound from the remaining live invocation budget and evidence-write allowance. Give the original invocation a guarded close using the existing ownership fence. Close on ordinary exit, and keep expiry as the safety path after crash or uncertain close. Neither close nor expiry proves provider execution or non-execution. Recovery still relies on stored evidence or pinned status. A new forward migration seeds missing work only after draining old writers, with no synthetic ambiguity, evidence rewrite, balance change, or hold release.

### Claiming and scheduling

Use a default-off worker with one claim at a time per FinOps instance. Claim in a short Read Committed transaction using locked eligible rows and skip locked selection ordered by next eligible time and stable work ID. Check the dispatch window, capability needed for the next action, due time, and remaining budget before issuing a token. Commit the token, PostgreSQL-timed expiry, attempt count, and provisional next eligible time together. A lost claim response never authorizes HTTP or a write. Read next-action prerequisites without taking financial locks in the claim path. Revalidate them before operating. Disabled capabilities exclude work from claim selection. A stored result can be recognized without provider or apply access.

Use eight total attempts by default. Each committed claim counts, even when its worker stops before doing work. Persist a provisional jittered exponential retry time from the five-second initial delay, capped at five minutes. An abandoned claim becomes eligible only after both its lease and recorded delay have elapsed. A valid worker can record a retry outcome and release its claim. The retry schedule stays durable across restarts. Proposed timing detail for review is bounded jitter around the exponential delay, with the cap applied after jitter. The attempt limit, delay, cap, and 30-second default lease are configurable.

Use PostgreSQL wall time with a strict earlier-than-expiry comparison. Treat expiry as eligibility for takeover. Match both token and lease on every worker write, including the final mutation of an apply. Use timeouts within the remaining lease for HTTP and database operations. Drop late replies under stale claims. A worker cannot extend ownership by waiting across the lease. A guarded database expiry transition can classify a final abandoned claim after rechecking durable results. This scheduling transition grants no further claim and does not permit the expired worker to write. An already committed effect can be recognized without another financial attempt.

### Route each claim from durable facts

Read committed work, evidence, and financial results after claim. Prefer committed terminal evidence or an already recorded reversal confirmation and use local apply when enabled. Detect a committed Phase 5.4 result and complete the work without provider I/O or another financial effect. Keep reversal discovery explicit.

For unresolved outcomes, use authenticated v1 status on the stored original instance and original provider request. Match exact intent and apply the existing revision and version checks. Provider identity mismatch is distinct from transport loss. Recovery sends no submit or reversal initiation request. A present matching terminal snapshot is recorded in its own short fenced transaction. Recheck the latest locked Payment version and current claim when recording. A stale but consistent observation cannot replace confirmed evidence. Reevaluate durable evidence before routing to local apply, retry, or handoff. Keep all HTTP outside JDBC transactions and distinguish an absent status from confirmed rejection.

| Durable observation | Recovery disposition |
| --- | --- |
| Saved application result | Complete the work with its existing correlation |
| Confirmed success or rejection, or a recorded reversal | Apply locally when enabled |
| Pending, `NOT_EXECUTED`, stale consistent status, or transient provider or database failure | Preserve evidence and funds, then retry within the durable budget |
| Explicit original-pin mismatch, contradictory evidence, or exhausted attempts | Preserve evidence and funds, then hand off to reconciliation |

### Atomic financial apply and lease validation

Preserve the Phase 5.4 standalone entry points and add transaction-participating use of the same guarded operations for recovery. Acquire Account and affected Ledger balances in the existing order, then Payment and the recovery work row. Evidence recording can take Payment then work and does not acquire an earlier financial lock. Claim and bookkeeping operations take work without later acquiring financial row locks. This avoids inversion with start and confirmation, which create work after locking Payment. A recovery apply checks claim ownership before applying and again at the final guarded completion using fresh PostgreSQL time. If either check fails, roll back the entire attempt. Hold and booked changes use the existing exact full-amount EUR seal or rejection release. Reversal uses the original exact inverse and leaves the original consumed hold intact.

Use the same database transaction for successful local apply and work completion. Evidence commits separately. When authorized explicit apply wins, detect the saved result and complete without new postings. Transient failures roll back and use the persisted recovery budget. Preserve any existing confirmed-rollback rule when shared financial code owns a retry, and do not retry an uncertain commit automatically in the same invocation. After an uncertain response, a later eligible recovery decision reads committed results and recovery state before any new action. Uncertain timing cannot authorize hold release or resubmission.

### Reconciliation and activation

Store handoff reason, work identity, durable attempt count, and last checked time when available. Keep handoff outside automatic claim selection across restarts. Proposed diagnostics surface is a restricted read-only database view or query exposed through existing internal operational access. Reveal neither tokens, credentials, nor raw provider responses. Guard mutation through explicit execute grants. Phase 6.1 owns manual resolution and requeue.

Keep the worker default-off independently of provider and local apply activation. New work persists while it is off. When provider HTTP is off, stored evidence can still be applied locally. When local apply is off, a candidate whose next action is financial apply remains unclaimed. Status work with provider HTTP enabled can still record verified evidence before the apply gate pauses it. A deliberately disabled capability is distinct from a transient failure of an enabled dependency.

### Verification and decision record

Use real PostgreSQL and a separate simulator JVM over HTTP to exercise crashes before and after execution, before evidence recording, and between evidence and financial application. Use barriers, independent sessions, controlled PostgreSQL times or deadlines, and role tests to prove dispatch-window and lease fencing, exact expiry, retry inheritance, atomic apply and completion, and no HTTP while financial locks are held. Verify safe activation, V16 migration, and old Payment, Ledger, and provider regressions. Use independent reconstruction for booked and available funds.

Record the accepted recovery boundaries in a new ADR linked from ADRs 0003, 0017, 0018, and 0019. Update the scoped diagrams and progress independently of learning. Cover lease expiry, evidence authority, ambiguous commit, and reconciliation handoff in learner material.

## Risks / Trade-offs

- A replacement simulator cannot recover facts lost with the original process. Keep the affected hold active and hand off the case.
- A claim can count even when the worker never called the provider. Durable accounting prevents indefinite cycling through crashes.
- Recovery cannot assume progress while a required capability is deliberately disabled. That queue remains visible to authorized diagnostics.

## Migration Plan

1. Keep recovery disabled. Pause new submissions and reversal confirmation recording, then drain in-flight invocations before migrating. Existing V15 submissions have no durable dispatch-window timestamp.
2. Apply the forward migration and grants, seed existing valid candidates idempotently, and compare stored evidence, holds, and history. Roll out writers that maintain the new records and dispatch windows before resuming the paused operations.
3. Enable recovery only after verifying the upgrade and required capabilities. For operational rollback, disable recovery and let leases drain or expire while preserving durable work, evidence, holds, and financial history.
