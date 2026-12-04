# Payment reconciliation delta

## Purpose

Compare original simulated payment executions with FinOps records using durable, replayable evidence. Surface discrepancies and give authorized operators a guarded way to handle recovery handoffs while preserving financial authority.

## ADDED Requirements

### Requirement: The simulator exposes a scoped immutable execution snapshot

The simulator SHALL export original payment executions through authenticated manifest and page endpoints. It SHALL bind snapshots to the original instance and use stable pagination over captured records. The export credential SHALL be scoped to those endpoints.

#### Scenario: RC-01 Export credential is scoped to the read-only export

- **WHEN** an authorized export credential requests a manifest or page
- **THEN** the simulator serves the export without changing payment execution state
- **AND** unauthenticated callers and credentials without export access are denied
- **AND** the export credential cannot submit, look up live status, or retrieve a reversal confirmation

#### Scenario: RC-02 A capture freezes the original execution records

- **WHEN** new execution or revision changes occur after a snapshot is taken
- **THEN** the original snapshot's identity, execution rows, and captured revisions remain stable across pages
- **AND** reversal confirmations are outside the export

#### Scenario: RC-03 Cursors and key requests address the same snapshot

- **WHEN** a caller pages or queries a bounded set of request IDs
- **THEN** the response uses the same snapshot and original simulator instance
- **AND** a cursor from another snapshot cannot access its pages

#### Scenario: RC-04 The original instance is unavailable

- **WHEN** the original simulator is unavailable or a replacement cannot attest to its data
- **THEN** the run records a coverage gap for the affected input
- **AND** the replacement cannot provide coverage for that instance

#### Scenario: RC-05 Simulator snapshot capacity and lifetime are bounded

- **WHEN** the simulator reaches its configured active-snapshot capacity
- **THEN** new captures are refused while existing unexpired snapshots remain readable
- **AND** an expired snapshot cannot serve further pages

### Requirement: Verified coverage requires a manifest and complete input

FinOps SHALL require an explicit coverage manifest and a verified complete page sequence to accept an interval as fully covered. It SHALL record gaps for unverifiable intervals or key checks and enforce configurable limits for window duration, page size, total imported records, and provider request timeouts.

#### Scenario: RC-06 A verified window contains no executions

- **WHEN** the manifest attests to the entire interval and the page sequence proves the captured window is empty
- **THEN** the run records full coverage and zero exported executions for that interval

#### Scenario: RC-07 The manifest attests to only part of the window

- **WHEN** the manifest covers only part of the requested interval or cannot attest to a portion of retained history
- **THEN** the run identifies the uncovered interval as a coverage gap

#### Scenario: RC-08 The page sequence cannot be verified

- **WHEN** a page is missing, malformed, out of sequence, or cannot verify the declared end of the sequence
- **THEN** the affected coverage remains incomplete
- **AND** the imported prefix cannot establish absence for that interval

#### Scenario: RC-09 A configured hard limit blocks a complete import

- **WHEN** the requested window, page size, total imported records, or provider request time exceeds its configured limit
- **THEN** the run records the affected coverage gap
- **AND** truncation cannot be reported as complete coverage

### Requirement: Capture and checkpoint advance in one durable commit

FinOps SHALL persist the snapshot identity, each verified page or key response, and its checkpoint atomically. Resume SHALL reuse only the same snapshot. A lost or expired source snapshot SHALL leave partial progress and a coverage gap when required input is still missing.

#### Scenario: RC-10 A crash interrupts a page commit

- **WHEN** import stops before or after a page transaction commits
- **THEN** the page and checkpoint are both absent or both durable
- **AND** resume starts from committed progress in the same snapshot

#### Scenario: RC-11 An exact page is fetched again

- **WHEN** the snapshot, page cursor or key request, and contents match one already committed
- **THEN** importing it again inserts no record or finding and does not advance the checkpoint a second time
- **AND** observing the same captured row position through both paging and key lookup does not create a source duplicate

#### Scenario: RC-12 A cursor returns different contents

- **WHEN** a repeated cursor or identical key request in one snapshot returns different contents
- **THEN** FinOps records a snapshot integrity failure and marks the affected coverage incomplete
- **AND** confirmed findings remain intact

#### Scenario: RC-13 A snapshot disappears during pagination

- **WHEN** the simulator expires, restarts, or loses the snapshot before required input is complete
- **THEN** FinOps retains its committed input and checkpoint and records the uncovered scope
- **AND** a fresh snapshot starts a separate run

#### Scenario: RC-14 A snapshot disappears during cross-window checks

- **WHEN** window pages have completed but the source snapshot disappears before required request-ID checks finish
- **THEN** FinOps records coverage gaps for the unchecked keys
- **AND** missing findings that depend on those checks stay provisional

### Requirement: Comparison uses frozen time windows and cross-window identity

FinOps SHALL select candidates in UTC half-open windows using immutable internal submission start and provider first execution. It SHALL match by original simulator instance and provider request ID across the captured inputs. For a FinOps-only candidate, confirmed absence SHALL require verified key coverage and the original dispatch window to have ended before provider capture.

#### Scenario: RC-15 A timestamp equals a window boundary

- **WHEN** submission start or first execution equals the start or end of a requested window
- **THEN** the start is included and the end is excluded

#### Scenario: RC-16 Revisions and local lifecycle updates leave membership stable

- **WHEN** provider evidence advances or FinOps changes a Payment lifecycle after the original time was stamped
- **THEN** the original execution or submission remains associated with the same window

#### Scenario: RC-17 Counterparts fall in adjacent windows

- **WHEN** one side of a matching pair falls outside the requested window
- **THEN** FinOps uses frozen cross-window input for the same identity and avoids a missing finding when the counterpart is present
- **AND** provider-side lookups use the captured snapshot and their results are saved for replay

#### Scenario: RC-18 A local submission is absent from complete provider input

- **WHEN** a FinOps submission's dispatch window ended before the provider capture and the same key is absent from verified cross-window provider input
- **THEN** the run can confirm a missing provider counterpart as of that capture

#### Scenario: RC-19 Dispatch or key coverage is uncertain

- **WHEN** dispatch is still open, ends at or after capture, has no reliable end, or the provider key check is incomplete
- **THEN** the missing provider counterpart stays provisional

#### Scenario: RC-20 The provider record has no FinOps counterpart

- **WHEN** captured provider execution has no matching request on the original instance in a complete frozen cross-window internal check
- **THEN** the run confirms a missing internal counterpart as of the internal capture
- **AND** an unverifiable internal key check leaves the finding provisional

#### Scenario: RC-21 Historical timestamps cannot be established

- **WHEN** a historical record lacks a reliable submission-start, dispatch-end, or first-execution fact needed by the comparison
- **THEN** the run shows the limitation and preserves provisional absence where relevant
- **AND** mutable lifecycle timestamps cannot manufacture coverage or window membership

### Requirement: Exact replay uses both saved inputs

FinOps SHALL preserve the frozen internal input, saved provider capture and cross-window results, both capture times, and coverage for deterministic comparison. Completed captures SHALL replay independently of simulator availability. Fresh comparisons SHALL use new captures. Captures, checkpoints, finding transitions, and audits SHALL remain retained without automatic expiry.

#### Scenario: RC-22 Local state changes after comparison

- **WHEN** a completed run is replayed after Payment evidence or lifecycle changes
- **THEN** the comparison uses both original inputs, capture times, and coverage and returns the original comparison result

#### Scenario: RC-23 The simulator restarts after import completes

- **WHEN** an operator replays a completed capture after simulator restart or snapshot expiry
- **THEN** replay succeeds using saved inputs without contacting either a simulator or live financial data

#### Scenario: RC-24 A fresh run evaluates late evidence

- **WHEN** an operator starts a fresh comparison after additional records or revisions arrive
- **THEN** it records new input captures and evaluates the new facts without rewriting the previous run

### Requirement: Comparison distinguishes source defects from lifecycle timing

FinOps SHALL report duplicate source keys, exact intent mismatches, and provider evidence discrepancies separately from local application state. It SHALL compare exact minor units and currency and preserve both capture times. Export inputs and findings SHALL remain investigative records.

#### Scenario: RC-25 A provider key is duplicated within one snapshot

- **WHEN** distinct positions in the same snapshot contain a duplicate key, with identical or conflicting values
- **THEN** FinOps reports a duplicate and retains the observations without selecting a winner

#### Scenario: RC-26 Captured payment terms differ

- **WHEN** matching unique identities disagree on exact amount, currency, or beneficiary
- **THEN** FinOps reports the affected intent discrepancy without rounding or changing either side

#### Scenario: RC-27 Verified evidence is awaiting local apply

- **WHEN** committed terminal evidence agrees with the export and the local outcome is still unapplied
- **THEN** FinOps reports a confirmed outcome awaiting local apply rather than an evidence conflict

#### Scenario: RC-28 FinOps evidence is absent or older and consistent

- **WHEN** the provider shows a terminal result and FinOps has absent evidence or an older consistent pending revision
- **THEN** FinOps reports provider evidence lag without recording the export as financial evidence

#### Scenario: RC-29 The provider export has an older consistent revision

- **WHEN** a frozen export shows an older consistent snapshot and FinOps already holds a newer result
- **THEN** FinOps records a capture timing difference rather than a contradiction

#### Scenario: RC-30 Confirmed evidence contradicts the captured outcome

- **WHEN** the sources disagree at the same provider revision or have incompatible terminal outcomes
- **THEN** FinOps reports an evidence conflict and preserves both observations

### Requirement: Finding transitions are stable and evidence ordered

FinOps SHALL identify findings by original simulator instance, provider request ID, and discrepancy type. It SHALL append transitions as comparable evidence changes a finding. Run completion order and incomplete coverage SHALL NOT overwrite confirmed findings.

#### Scenario: RC-31 Repeated results share one persistent finding

- **WHEN** overlapping windows or exact replay produce the same discrepancy from the same facts
- **THEN** FinOps retains one finding identity and avoids duplicate transitions

#### Scenario: RC-32 Fresh evidence clears or reopens a finding

- **WHEN** inputs are at least as recent on both sides, newer on at least one, and provide sufficient comparable evidence
- **THEN** FinOps appends an auditable transition when the discrepancy changes
- **AND** clearance requires evidence that the underlying discrepancy is gone

#### Scenario: RC-33 A stale or incomparable run finishes later

- **WHEN** a late-finishing run has older input or one source is older and the other newer
- **THEN** its observations remain available in run history without replacing the current finding state

#### Scenario: RC-34 An incomplete result follows a confirmed finding

- **WHEN** a fresh run lacks coverage needed to check an already confirmed discrepancy
- **THEN** the confirmed finding and operator history remain visible and unchanged by the incomplete comparison

### Requirement: Operator commands are permissioned duplicate first and audited

The operator CLI SHALL use separate inspection, execution, disposition, and requeue permissions. PostgreSQL SHALL derive audit actors from the authenticated identity. Disposition and requeue SHALL bind a command UUID to the exact authorized request, and a new command SHALL check the expected case revision.

#### Scenario: RC-35 Roles can perform only their authorized operations

- **WHEN** a principal uses inspection, run or replay, disposition, requeue, or direct database access
- **THEN** only explicitly granted actions succeed
- **AND** imported records remain access-restricted and routine output omits secrets and raw payloads
- **AND** runs and replay require operator invocation

#### Scenario: RC-36 Operators acknowledge or escalate a finding

- **WHEN** an authorized operator submits `ACKNOWLEDGED` or `ESCALATED` with a reason and case or evidence reference
- **THEN** the audit records the authenticated actor, action, target, reason, reference, and result
- **AND** the action leaves finding clearance to comparable evidence

#### Scenario: RC-37 An exact command retry uses the saved result

- **WHEN** an authorized actor repeats a disposition or requeue with the same UUID and exact details after the case revision changes
- **THEN** the original result returns without another mutation or audit operation

#### Scenario: RC-38 A UUID is reused with changed command details

- **WHEN** a disposition or requeue UUID is reused with different bound details
- **THEN** the operation returns a conflict and leaves the original command and case unchanged

#### Scenario: RC-39 Two new commands race on one revision

- **WHEN** two operators submit new commands against the same case revision
- **THEN** one state change advances the revision and the other is rejected as stale
- **AND** the audit preserves the authorized decisions and their outcomes

### Requirement: A guarded requeue preserves the original financial authority

Authorized requeue SHALL affect one eligible parked work item and SHALL commit queue state, a bounded fresh cycle, and audit atomically while preserving prior attempt history. Payment and Ledger SHALL retain authority over evidence and effects under the [financial invariants](../../../../../../docs/financial-invariants.md).

#### Scenario: RC-40 An exhausted or recoverable pin-mismatch item is released

- **WHEN** an authorized operator requeues one parked item whose required original status lookup or verified local evidence is usable
- **THEN** it becomes eligible for one new bounded recovery cycle under the existing guards
- **AND** prior reason and attempt count are retained
- **AND** the original pin and provider request are preserved

#### Scenario: RC-41 A case lacks a trusted basis for requeue

- **WHEN** the original pin remains unavailable without usable committed evidence, or an evidence conflict remains unexplained
- **THEN** the item stays parked and its unresolved hold remains active
- **AND** a snapshot or operator disposition cannot substitute for Payment evidence

#### Scenario: RC-42 A recorded reversal is requeued

- **WHEN** eligible parked reversal work has its already verified confirmation
- **THEN** recovery reuses that confirmation through the existing guarded reversal application
- **AND** reconciliation does not discover or initiate a reversal

#### Scenario: RC-43 A queue write fails or its commit response is lost

- **WHEN** requeue rolls back or its commit response is uncertain
- **THEN** PostgreSQL preserves either the prior case or one committed queue transition with its audit
- **AND** retry returns any saved result without starting a second cycle

#### Scenario: RC-44 An authorized financial apply already committed

- **WHEN** requeue discovers a previously committed applicable financial result
- **THEN** the existing result is recognized and audited without starting a new recovery cycle or booking another effect
