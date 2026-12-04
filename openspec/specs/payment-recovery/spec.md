# payment-recovery Specification

## Purpose

Recover unresolved outbound payment outcomes and recorded reversals through durable PostgreSQL work and authoritative provider evidence. Preserve funds held for uncertain outcomes and surface cases that require reconciliation.

## Requirements

### Requirement: Recovery work is durable and separate from Payment lifecycle

FinOps SHALL maintain separate durable work for every unresolved `SUBMISSION_STARTED` payment and every recorded unapplied reversal. New work SHALL commit with submission start or reversal confirmation. Existing candidates SHALL be seeded without changing Payment evidence, holds, or booked history.

#### Scenario: PR-01 Submission stops without an ambiguity observation

- **WHEN** submission start commits and FinOps stops before HTTP or before any ambiguity or provider evidence is recorded
- **THEN** the durable outcome work exists and the active hold remains
- **AND** recovery can find it without relying on an ambiguity observation

#### Scenario: PR-02 Start or confirmation transaction rolls back

- **WHEN** submission start or reversal confirmation fails to commit
- **THEN** its associated work creation also rolls back

#### Scenario: PR-03 Reversal confirmation commits before local apply

- **WHEN** a verified reversal confirmation commits and FinOps stops before applying it
- **THEN** durable reversal work exists and the original settlement and consumed hold remain intact

#### Scenario: PR-04 Existing candidates are seeded safely

- **WHEN** upgrade sees unresolved started payments, started payments with stored terminal evidence, and recorded unapplied reversals
- **THEN** each eligible candidate gets one work record, including payments with no ambiguity observation
- **AND** repeating the seed adds no duplicate and preserves original evidence, versions, holds, and journals

### Requirement: Live dispatch has a durable window before recovery

FinOps SHALL record a dispatch window when start commits. Recovery SHALL wait until the submitting invocation closes the window or it expires. Close or expiry SHALL confer recovery eligibility only and SHALL leave unresolved holds active.

#### Scenario: PR-05 The original dispatch window is open

- **WHEN** a worker encounters a started payment while its dispatch window is open and unexpired
- **THEN** it cannot claim the work, contact the provider for it, or spend a recovery attempt

#### Scenario: PR-06 The winning invocation closes its window

- **WHEN** the submitting invocation exits and closes its window using its original ownership fence
- **THEN** eligible recovery may start without waiting for the abandoned-window deadline

#### Scenario: PR-07 The original invocation cannot close its window

- **WHEN** the invocation crashes and PostgreSQL observes dispatch-window expiry
- **THEN** recovery can claim the work even if there is no recorded ambiguity
- **AND** window expiry does not establish whether the provider executed and does not release the hold

### Requirement: Recovery claims are bounded and strictly fenced

Each FinOps instance SHALL own at most one recovery claim at a time. PostgreSQL SHALL prefer the oldest eligible unlocked work and break ties deterministically. Each committed claim SHALL have a new token and a PostgreSQL-timed lease, defaulting to a configurable 30 seconds.

#### Scenario: PR-08 Eligible jobs compete for workers

- **WHEN** multiple instances claim eligible work and the oldest candidate row is locked
- **THEN** each winner owns one distinct claim, and the next oldest eligible unlocked row is preferred
- **AND** equally eligible rows follow the stable tie break

#### Scenario: PR-09 Claim commit cannot be confirmed

- **WHEN** claiming work rolls back or the worker cannot confirm its commit
- **THEN** that invocation makes no provider call or recovery write under the ambiguous claim
- **AND** any committed claim remains subject to ordinary expiry and accounting

#### Scenario: PR-10 Claim token is stale or exactly expired

- **WHEN** a worker presents a replaced token, or PostgreSQL time reaches or passes the current lease expiry
- **THEN** its evidence, apply, completion, retry, and handoff writes are rejected
- **AND** any late HTTP reply authorizes no mutation under that claim

#### Scenario: PR-11 An abandoned claim expires

- **WHEN** a worker stops after claim commit and another instance later becomes eligible to acquire the work
- **THEN** the replacement inherits persisted progress and receives a fresh token
- **AND** both the old lease expiry and next eligible time must have arrived

### Requirement: Provider recovery is a pinned read-only status check

Recovery SHALL prefer committed matching terminal evidence. When provider lookup is needed, it SHALL query status on the original authenticated pinned simulator using the original provider request and intent, outside financial transactions. Recovery SHALL never resubmit a payment, repin it, initiate a reversal, or release a hold from uncertainty alone.

#### Scenario: PR-12 Committed terminal evidence is already present

- **WHEN** recovery claims a payment with committed confirmed success or rejection
- **THEN** it proceeds to local apply without provider HTTP and uses the existing settlement or release rules

#### Scenario: PR-13 Provider executed before FinOps lost the result

- **WHEN** pinned authenticated status returns a matching terminal snapshot after a lost response or interruption before evidence recording
- **THEN** recovery commits that evidence separately under existing revision rules before applying it
- **AND** the resulting financial effect commits exactly once

#### Scenario: PR-14 Status is pending or reports NOT_EXECUTED

- **WHEN** the original pinned instance returns `PENDING` or `NOT_EXECUTED`
- **THEN** recovery retains the hold, schedules eligible retry within budget, and never sends a submission

#### Scenario: PR-15 An older consistent observation is returned

- **WHEN** the original pinned status gives an older snapshot that the evidence rules classify as stale but consistent
- **THEN** it cannot overwrite confirmed evidence or authorize an effect of its own
- **AND** recovery may continue within budget, preferring any committed terminal evidence

#### Scenario: PR-16 Lookup runs while database state changes

- **WHEN** provider HTTP is waiting and another transaction changes the Payment version
- **THEN** HTTP holds no financial database transaction or lock
- **AND** recovery records a valid observation under the locked current version and existing revision rules only with a valid claim

#### Scenario: PR-17 Recorded reversal work is ready

- **WHEN** recovery claims a recorded unapplied reversal
- **THEN** it applies the stored confirmation through the existing duplicate-first reversal and makes no provider call
- **AND** discovery of new confirmations stays explicit

### Requirement: Recovery application and completion share an atomic commit

A recovery worker SHALL check the current unexpired claim in the same transaction as its financial apply and work completion. It SHALL preserve the existing financial guards and keep evidence recording separate. It SHALL recognize a financial effect already committed by an authorized explicit apply.

#### Scenario: PR-18 Apply and completion succeed together

- **WHEN** a valid recovery claim processes committed terminal evidence or a recorded reversal
- **THEN** the appropriate financial effect and work completion become visible together
- **AND** the evidence, amount, hold, and journal rules from the original application remain in force

#### Scenario: PR-19 Failure after provisional apply rolls back completion and money

- **WHEN** recovery fails after provisional financial writes or completion but before the transaction commits
- **THEN** neither the new effect nor completion commits, while separately committed evidence remains available

#### Scenario: PR-20 The lease expires during a recovery apply

- **WHEN** a worker reaches the final database validation after its lease expires or token ceases to be current
- **THEN** the whole recovery transaction rolls back, including financial writes and completion

#### Scenario: PR-21 An apply commit response is lost

- **WHEN** the worker cannot confirm the outcome of apply or completion commit
- **THEN** a later valid recovery observation rechecks PostgreSQL for the durable work and effect before further action
- **AND** a committed effect never posts twice

#### Scenario: PR-22 Authorized explicit apply already completed the effect

- **WHEN** a valid recovery claim observes a saved settlement, rejection, or reversal from authorized explicit apply
- **THEN** it completes the work using that saved result with no provider call or additional booked effect

### Requirement: Recovery uses a durable bounded retry budget

Every committed claim SHALL count as one attempt, including a crash before work. Retry timing and limit SHALL be configurable. Defaults SHALL be eight total attempts and jittered exponential backoff from a five-second initial delay, capped at five minutes. Attempt counts and next eligible times SHALL survive worker changes.

#### Scenario: PR-23 Pending or transient work schedules another attempt

- **WHEN** a retryable result occurs within budget, including transient provider or database errors
- **THEN** recovery persists the next eligible time with jitter and leaves committed evidence and holds intact

#### Scenario: PR-24 A worker stops before updating its retry schedule

- **WHEN** a worker crashes after claim commit and before recording a result
- **THEN** the claim still counts and the inherited retry timing remains enforceable

#### Scenario: PR-25 The final attempt fails or is abandoned

- **WHEN** the last allowed claim ends unresolved or expires without a result
- **THEN** the work does not receive another claim and is durably handed to reconciliation
- **AND** an already committed completed effect is recognized instead of being reported as unresolved

#### Scenario: PR-26 Configuration changes preserve durable progress

- **WHEN** a worker restarts or another instance acquires work after backoff
- **THEN** earlier committed attempts and persisted due time are preserved
- **AND** configurable timing changes do not reset an existing attempt count or bypass a recorded eligibility time

### Requirement: Reconciliation handoff is durable and read-only in this phase

Pin mismatches, conflicting evidence, and exhausted budgets SHALL be surfaced in durable reconciliation records. Trusted diagnostics SHALL expose the work identity, reason, attempt count, and last checked time when available. Diagnostics SHALL be read-only. Handoff SHALL preserve unresolved holds and shall require Phase 6.1 for requeue or manual resolution.

#### Scenario: PR-27 The original pin is rejected

- **WHEN** an authenticated provider explicitly rejects the stored simulator pin
- **THEN** recovery durably records the pin-mismatch reason and stops automatic work for that item

#### Scenario: PR-28 Status contradicts the immutable intent or confirmed evidence

- **WHEN** status fails intent matching or the existing evidence rules detect a contradiction
- **THEN** recovery preserves prior evidence and funds and records a durable conflict reason

#### Scenario: PR-29 A reconciliation item survives restart

- **WHEN** a worker restarts or a later scheduler cycle encounters a handed-off item
- **THEN** it remains visible to authorized read-only diagnostics and receives no automatic claim, requeue, or resolution

#### Scenario: PR-30 The runtime or diagnostics role attempts unauthorized writes

- **WHEN** a caller tries to bypass guarded recovery writes or use diagnostics to mutate work, holds, or evidence
- **THEN** PostgreSQL denies the operation
- **AND** diagnostics reveal no claim tokens, credentials, or raw provider payloads

### Requirement: Recovery activation follows a coordinated cutover

Recovery SHALL default to disabled. FinOps SHALL pause new submissions and reversal confirmation recording, drain in-flight invocations, migrate and seed eligible work, and verify the upgraded writers before enabling recovery. A deliberately disabled capability SHALL prevent claiming the work that requires it without charging an attempt.

#### Scenario: PR-31 Recovery is off

- **WHEN** FinOps starts or operates with recovery disabled
- **THEN** no worker claims, probes, or applies, and the normal producers still persist durable work

#### Scenario: PR-32 Provider HTTP is disabled but local apply is enabled

- **WHEN** a candidate has usable committed outcome or reversal evidence
- **THEN** recovery may apply it locally without contacting the simulator
- **AND** work needing provider status waits without spending an attempt

#### Scenario: PR-33 Local apply is deliberately disabled

- **WHEN** the next action requires local financial apply while its capability is off
- **THEN** that work waits without a claim or attempt charge and can proceed after activation

#### Scenario: PR-34 Old writers are drained before seeding and recovery activation

- **WHEN** FinOps performs the coordinated upgrade and verifies seeded work before enabling recovery
- **THEN** legacy in-flight dispatch can no longer overlap activation, existing holds and evidence remain intact, and new writers create work atomically
