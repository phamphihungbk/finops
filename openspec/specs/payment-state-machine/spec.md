# payment-state-machine Specification

## Purpose

Establish durable outbound payment intent and distinguish verified provider evidence from local submission observations and financial completion. Preserve Account ownership and currency checks and Ledger authority over booked balances.

## Requirements

### Requirement: Payment creation persists an immutable authorized intent

An internal Payment entry point SHALL record a `CREATED` intent with distinct typed payment and provider request identifiers, initiating customer, source account, opaque beneficiary reference, and exact positive amount and currency. It SHALL verify source ownership and currency. A provider request ID SHALL be allocated and stored with the payment and used for every submission attempt.

#### Scenario: An owner creates a valid intent

- **WHEN** an initiating customer supplies an owned source account, a beneficiary reference, and positive EUR Money matching the source currency
- **THEN** one intent commits with both identifiers, version zero, and no provider evidence or ambiguous observation
- **AND** creation produces no hold, provider call, posting, or event

#### Scenario: The owned source account is inactive

- **WHEN** a valid source belongs to the customer and has the matching currency but is pending or blocked
- **THEN** creation succeeds without authorizing future debit or reservation

#### Scenario: Intent validation fails

- **WHEN** the source is missing or belongs to a different customer, or the currency, amount, or beneficiary reference is invalid
- **THEN** no payment intent or provider request ID binding commits
- **AND** the ownership denial does not reveal whether the source exists for a different customer

#### Scenario: The intent is read again

- **WHEN** an existing intent is reloaded or receives an accepted state-changing update
- **THEN** its payment and provider request IDs, customer, source, beneficiary, amount, and currency retain their original values

### Requirement: Payment lifecycle is distinct from provider evidence

A provider snapshot or ambiguous observation SHALL be applied only after the local payment has reached `SUBMISSION_STARTED`. A confirmed provider outcome SHALL update evidence without completing local settlement or rejection. Phase 5.1 SHALL expose intent creation and guarded evidence recording, with submission and financial transitions exercised only through controlled fixtures or later phases.

#### Scenario: Provider input arrives before submission started

- **WHEN** a snapshot or timeout is applied to a `CREATED` intent
- **THEN** the transition is rejected and the stored row, version, and timestamps are unchanged

#### Scenario: Provider success or rejection is confirmed

- **WHEN** matching terminal evidence is accepted for a `SUBMISSION_STARTED` payment
- **THEN** the evidence is recorded and the local state remains `SUBMISSION_STARTED`
- **AND** no hold, journal, settlement, or rejection effect is posted in Phase 5.1

### Requirement: PostgreSQL guards payment transitions

The runtime role SHALL use a guarded PostgreSQL operation for payment updates. The operation SHALL enforce the legal transition and expected version together. Runtime roles SHALL have no direct payment row update privilege. A state-changing commit SHALL increment the version once. Rejected and no-op inputs SHALL preserve the row, version, and timestamps.

#### Scenario: A state-changing update has a stale version

- **WHEN** an otherwise applicable input would change the payment but its expected version differs from the current version
- **THEN** the operation returns a version conflict and leaves the payment unchanged

#### Scenario: Two writers race using the same payment version

- **WHEN** two independent sessions submit different applicable updates with the same expected version
- **THEN** at most one advances the version and the other observes the new state without overwriting it

#### Scenario: A guarded transition rolls back

- **WHEN** a transaction fails after applying a provisional payment update
- **THEN** an independent PostgreSQL session observes the original payment row and version

#### Scenario: A runtime caller attempts a direct update

- **WHEN** the restricted runtime role attempts to update a payment row directly, including its immutable intent or lifecycle
- **THEN** PostgreSQL denies the operation

### Requirement: Provider snapshots are matched and ordered before application

Each provider snapshot SHALL carry its request ID, revision, beneficiary reference, exact amount and currency, and typed outcome. FinOps SHALL verify all echoed intent fields before evaluating an update. Exact duplicates SHALL return `ALREADY_RECORDED` even with a stale expected version. Recorded terminal evidence SHALL retain its original revision and outcome.

#### Scenario: A provider snapshot does not match the intent

- **WHEN** the provider request ID, beneficiary, exact amount, or currency differs from the immutable payment intent
- **THEN** the snapshot is rejected and the payment row is unchanged

#### Scenario: A matching snapshot advances evidence

- **WHEN** a matching first snapshot or later advancement from pending to a confirmed terminal result arrives with a current expected version
- **THEN** the snapshot is stored at its provider revision and the payment version advances once

#### Scenario: An identical snapshot repeats after another update

- **WHEN** the same matched snapshot and provider revision are supplied again with a stale expected version
- **THEN** the operation returns `ALREADY_RECORDED` without writing

#### Scenario: An old pending snapshot follows a newer snapshot

- **WHEN** an older `Pending` snapshot arrives out of order after newer confirmed evidence
- **THEN** the operation returns stale evidence and preserves the newer snapshot

#### Scenario: Provider evidence is contradictory

- **WHEN** the provider changes evidence at the same revision, reissues pending evidence at a higher revision, sends newer pending evidence after a terminal result, or sends a different or reissued terminal result after terminal evidence was recorded
- **THEN** the operation returns an evidence conflict and preserves the original payment row, including its terminal snapshot when present

### Requirement: Ambiguity is a separate submission observation

FinOps SHALL record only the latest ambiguous observation by positive local submission attempt number. A timeout SHALL contain no provider revision or inferred provider result. It SHALL preserve previously confirmed evidence and local lifecycle. Duplicate and older ambiguous observations SHALL be no-ops.

#### Scenario: A timeout follows known or unknown provider evidence

- **WHEN** a `SUBMISSION_STARTED` payment receives a timeout for a newer attempt at the current expected version
- **THEN** the observation is recorded separately and any confirmed provider evidence stays unchanged
- **AND** the timeout by itself authorizes neither a financial effect nor a failed local payment

#### Scenario: An ambiguous observation repeats or arrives late

- **WHEN** a timeout repeats for the latest recorded attempt or arrives for an older attempt
- **THEN** the observation, provider evidence, lifecycle state, version, and timestamps all remain unchanged

### Requirement: The simulator associates one intent with each provider request ID

The in-memory simulator SHALL bind a request ID to canonical beneficiary, currency, and exact minor-unit amount on receipt, before execution. Matching requests SHALL reuse the same provider operation when it exists. Changed intent under the same request ID SHALL fail without overwriting the binding or executing an additional operation.

#### Scenario: A matching request repeats after execution

- **WHEN** an already executed intent is submitted again with the same provider request ID and canonical fields
- **THEN** the simulator returns its current snapshot and revision without executing another operation

#### Scenario: A matching request repeats after a pre-execution timeout

- **WHEN** a retry matches a binding for which no operation executed and the script permits execution
- **THEN** the retry can execute the original intent once under the original request ID

#### Scenario: Changed intent reuses a bound request ID

- **WHEN** a request changes the beneficiary, currency, or exact amount under a bound key, including a key bound before a pre-execution timeout
- **THEN** the simulator returns a conflict and leaves its binding and provider operation state unchanged

### Requirement: The simulator exposes deterministic evidence and ambiguous observations

The simulator SHALL script pending, success, rejection, timeout before execution, and lost response after execution. Provider revisions SHALL increase per request ID when its snapshot advances. Repeated reads and submissions of an executed operation SHALL retain its current revision. Only an explicit simulator step SHALL advance pending state.

#### Scenario: Submission yields a known provider result

- **WHEN** the script executes a submission as pending, success, or rejection
- **THEN** it returns the corresponding typed snapshot, with matching intent fields and an initial provider revision

#### Scenario: A pending operation is read and then explicitly advanced

- **WHEN** a caller repeats submission or looks up a pending operation and then explicitly advances its script to a terminal outcome
- **THEN** the reads return unchanged evidence at the original revision, the explicit step increases the revision, and later reads return the terminal snapshot

#### Scenario: Two different failures look equally ambiguous

- **WHEN** one invocation times out before executing and another loses its response after executing
- **THEN** both return the same ambiguous outcome without provider revision or terminal evidence
- **AND** status lookup by the original request ID returns no executed operation for the first case and the stored provider snapshot for the second
