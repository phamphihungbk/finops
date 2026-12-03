# financial-invariant-verification Specification

## Purpose

Verify that supported funding, transfers, and reversals preserve the project's accounting and transaction invariants when exercised together on PostgreSQL.

## Requirements

### Requirement: Mixed histories preserve financial invariants

Verification SHALL exercise seeded histories of funding, transfers, reversals, rejections, and retries on PostgreSQL. Independent command and sealed-posting checks SHALL agree with stored outcomes and projections after each committed or rejected step.

#### Scenario: Operations change or conserve customer value according to their effect

- **WHEN** a seeded mixed history completes a funding, transfer, or reversal step
- **THEN** every committed journal balances by currency and every affected customer projection matches both independent checks
- **AND** funding increases shared cash and total customer deposits by the authorized amount
- **AND** transfers and reversals preserve total customer deposits and leave shared cash unchanged

#### Scenario: A reversal compensates one original transfer

- **WHEN** a generated reversal succeeds
- **THEN** exactly one linked journal contains the inverse of the original lines, the original history is unchanged, and the customer balances remain nonnegative

#### Scenario: A rejected or repeated operation changes no financial state

- **WHEN** a step rejects an operation or replays an already committed result
- **THEN** committed operation rows, replay bindings, journals, postings, and projections are unchanged by that step

#### Scenario: The independent checks detect incorrect state

- **WHEN** a test fixture introduces a wrong posting, wrong projection, or extra effect into the observed state
- **THEN** the verification identifies the discrepancy even when a wrong posting and its matching wrong projection agree with each other

### Requirement: Abort and concurrency outcomes preserve one financial effect

Barrier-controlled PostgreSQL tests SHALL verify mixed-operation interleavings and rollback near journal writes. Committed outcomes and balances SHALL match a legal serial execution subject to the observed order and preserve uniqueness for each logical operation.

#### Scenario: Funding, a competing debit, and reversal overlap

- **WHEN** funding, recipient spending, and reversal contend on overlapping accounts
- **THEN** observed results and committed rows agree with a serial order allowed by the recorded barriers
- **AND** customer balances remain nonnegative and projections match independent sealed-posting totals

#### Scenario: A retry competes with a duplicate request

- **WHEN** a failed attempt rolls back and the retry contends with another submission of the same logical operation
- **THEN** at most one financial effect commits and any matching successful replay refers to that result

#### Scenario: A financial write fails after earlier operations have committed

- **WHEN** a failure interrupts posting assembly or commit after journal seal in a mixed history
- **THEN** an independent database observation finds no partial operation row, replay binding, journal, posting, or projection change from the failure
- **AND** earlier committed state remains intact and an eligible retry can commit one effect

### Requirement: Failures provide reproducible evidence

Verification SHALL report enough input and scheduling evidence for a failing case to be reproduced with fresh data.

#### Scenario: A generated history fails

- **WHEN** a generated invariant check fails
- **THEN** it reports the seed, failing step, and generated command trace, including a reduced trace when shrinking succeeds

#### Scenario: A coordinated schedule fails

- **WHEN** a concurrency or injected-failure assertion fails
- **THEN** the report identifies the schedule, participating operations, reached barriers, and observed outcomes
