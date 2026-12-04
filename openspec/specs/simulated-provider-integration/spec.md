# simulated-provider-integration Specification

## Purpose

Submit a reserved outbound payment across an authenticated simulator HTTP boundary while preserving financial holds, provider identity, and trustworthy evidence through uncertain outcomes.

## Requirements

### Requirement: Provider integration is explicit and bounded

FinOps SHALL default provider integration to disabled. Enabling it SHALL require an explicit base URL and environment-supplied credential. Submission SHALL remain internal and use a configurable per-instance admission limit with immediate rejection at capacity.

#### Scenario: PI-01 FinOps starts with provider integration disabled

- **WHEN** FinOps starts with default settings and no simulator
- **THEN** it starts normally, issues no simulator calls, and exposes no customer-facing Payment endpoint

#### Scenario: PI-02 Enabled settings are invalid

- **WHEN** the feature is enabled without an explicit valid URL or environment credential, or its timing or admission settings are invalid
- **THEN** FinOps refuses the configuration before dispatch and does not disclose credentials

#### Scenario: PI-03 Submission reaches the per-instance limit

- **WHEN** all configured slots are occupied and another invocation requests admission
- **THEN** the invocation is rejected immediately without queueing, identity lookup, state change, or attempt allocation
- **AND** a slot becomes available when an admitted invocation exits, including on failure or cancellation

### Requirement: A committed guarded start alone authorizes dispatch

FinOps SHALL pin the simulator before start. A guarded PostgreSQL transition SHALL verify ownership, active Account status, expected version, and a matching active hold to commit `SUBMISSION_STARTED`, the pinned instance, and attempt one. Only the invocation that confirms the commit SHALL be allowed to dispatch.

#### Scenario: PI-04 Identity cannot be pinned

- **WHEN** identity discovery fails or the invocation is stopped before start
- **THEN** the payment remains `RESERVED` and cancellable, with its hold active and no allocated attempt

#### Scenario: PI-05 An eligible reserved payment starts submission

- **WHEN** the authorized invocation pins the simulator and the guarded start commits
- **THEN** an independent PostgreSQL session can see the new lifecycle, pinned instance, and first attempt before submit arrives
- **AND** submit runs outside a JDBC transaction with no financial locks held, and the original intent and hold are unchanged

#### Scenario: PI-06 The actor, expected version, or required hold is invalid

- **WHEN** the payment is missing, unowned, outside the permitted lifecycle, presented with a stale version for a new start, or lacks its matching active hold
- **THEN** no attempt or provider submission is authorized and missing or unowned payments disclose no state

#### Scenario: PI-07 A block or cancellation wins the race to start

- **WHEN** blocking or cancellation commits before the start guard can authorize submission
- **THEN** no submit is sent
- **AND** blocking leaves `RESERVED` and cancellable with an active hold, while cancellation leaves terminal `CANCELLED` and the hold released

#### Scenario: PI-08 Start wins the race with block or cancellation

- **WHEN** start commits before a subsequent block or cancellation can take effect
- **THEN** the start winner can dispatch and the hold stays active
- **AND** cancellation is rejected and account blocking cannot undo the committed start

#### Scenario: PI-09 A start command repeats or races another start

- **WHEN** an authorized start observes another invocation's committed `SUBMISSION_STARTED`
- **THEN** it returns `ALREADY_STARTED` without allocating an attempt, changing the pin, or sending a submission, even with a stale version

#### Scenario: PI-10 The start commit fails or is uncertain

- **WHEN** the start transaction fails or its commit cannot be confirmed
- **THEN** the invocation sends nothing
- **AND** rollback leaves the payment reserved and a committed but unconfirmed start cannot authorize a repeated invocation to send

#### Scenario: PI-11 A later attempt is allocated before sending

- **WHEN** the winning invocation decides to retry
- **THEN** the later attempt has a higher durable number visible before HTTP handoff, with the original instance, provider request UUID, and intent
- **AND** a failed or uncertain allocation authorizes no send for that attempt

#### Scenario: PI-12 The process stops after allocating an attempt

- **WHEN** FinOps stops after start or retry allocation and before the result is recorded
- **THEN** the allocation and hold survive if committed, and restarting FinOps or repeating start does not dispatch the payment

### Requirement: The HTTP contract authenticates and validates provider-facing data

The simulator SHALL run as a separate HTTP process and authenticate its v1 identity, submit, and status endpoints. Submit and status SHALL require the pinned instance ID and identify the operation by its provider request UUID. The submit body SHALL carry only the opaque beneficiary reference, exact integer minor units, and currency.

#### Scenario: PI-13 An unauthenticated caller tries to use any endpoint

- **WHEN** authentication is missing or invalid on identity, submit, or status
- **THEN** the simulator denies the call without binding a request or returning provider state

#### Scenario: PI-14 A submit request violates v1 schema or semantics

- **WHEN** a request contains missing, repeated, unknown, mistyped, or invalid fields, an invalid identifier, or an unsupported version
- **THEN** the simulator rejects it before binding or execution
- **AND** valid requests send no FinOps payment, customer, account, or hold identifiers

#### Scenario: PI-15 A snapshot violates v1 schema or intent identity

- **WHEN** a response has invalid shape, an unknown field, an invalid outcome or revision, or mismatching request ID, beneficiary, amount, or currency
- **THEN** the adapter rejects the snapshot and no confirmed Payment evidence is recorded from it

#### Scenario: PI-16 A matching request repeats at the pinned simulator

- **WHEN** the simulator receives the same provider request UUID and exact intent again
- **THEN** an existing operation returns its current snapshot without executing again
- **AND** a different intent conflicts even if the original request bound its key before execution

### Requirement: The process pin fences first sends, retries, and lookup

The simulator SHALL generate a new identity on each process start and check the supplied ID before binding, executing, or reading provider state. A mismatch SHALL terminate the invocation's send loop. The status adapter SHALL read only the pinned instance and SHALL confer no dispatch or release authority.

#### Scenario: PI-17 The simulator restarts before the first send

- **WHEN** the simulator restarts after identity discovery
- **THEN** the new instance rejects the old pin without binding or executing the first request
- **AND** the invocation does not adopt the new identity and the hold remains active

#### Scenario: PI-18 The simulator restarts after execution but before retry

- **WHEN** the old instance executes, its response is lost, and a new process receives the retry
- **THEN** the new process rejects the old pin before binding or execution, no further submission is sent, and ambiguity and the hold are preserved

#### Scenario: PI-19 Pinned status distinguishes the two timeout windows

- **WHEN** status is read after a pre-execution timeout or a lost post-execution response
- **THEN** the same process reports no execution or the current snapshot respectively, without advancing an operation
- **AND** another process cannot report status for the pinned instance

#### Scenario: PI-20 The normal simulator receives a control request

- **WHEN** an authenticated caller tries to invoke fault controls or explicit advancement on the normal simulator
- **THEN** those operations are unavailable and only the test harness can drive controlled faults or advancement

### Requirement: One deadline governs retries and HTTP handoff

The admitted invocation SHALL use one monotonic deadline. Defaults SHALL be 4 seconds overall, 500 ms connect timeout, 1 second per HTTP attempt, three sends including the first, and jittered delays of 50–150 ms. Values SHALL be configurable. Only transport failures, per-attempt timeouts, and HTTP 502, 503, or 504 SHALL permit another send within the budget.

#### Scenario: PI-21 A retryable outcome occurs within the budget

- **WHEN** a transport failure, per-attempt timeout, or HTTP 502, 503, or 504 occurs and time and attempts remain
- **THEN** the retry waits within configured jitter bounds, commits a fresh attempt, and sends the same pinned request and intent
- **AND** a lost response after execution cannot cause another provider execution on the same instance

#### Scenario: PI-22 A non-retryable response arrives

- **WHEN** the result is an instance mismatch, intent conflict, another HTTP error, or an invalid snapshot
- **THEN** no additional submission is sent and the specific failure is surfaced without releasing the hold or erasing earlier ambiguity

#### Scenario: PI-23 Time or attempt budget is exhausted

- **WHEN** preparation, HTTP calls, or backoff use up the overall deadline, or the configured maximum sends is reached
- **THEN** no additional request starts and no per-attempt HTTP budget exceeds the remaining time
- **AND** expiry after allocation but before handoff authorizes no HTTP request

#### Scenario: PI-24 A valid response ends the send loop

- **WHEN** the adapter accepts a valid `PENDING`, `SUCCEEDED`, or `REJECTED` snapshot
- **THEN** the invocation stops sending and hands the observation to evidence recording

### Requirement: Cancellation and deadlines preserve uncertainty accurately

FinOps SHALL treat cancellation or deadline expiry after HTTP handoff as ambiguous unless a valid provider response has arrived. Caller cancellation SHALL stop retries. A pre-handoff stop SHALL report an unsent attempt without clearing previously recorded evidence or ambiguity.

#### Scenario: PI-25 Cancellation or expiry occurs before handoff

- **WHEN** the caller cancels or the deadline expires before HTTP handoff
- **THEN** no submission is sent and no ambiguity is attributed to that unsent attempt
- **AND** a committed start stays `SUBMISSION_STARTED` with its active hold

#### Scenario: PI-26 Cancellation or expiry occurs during HTTP

- **WHEN** an attempt may have reached the simulator and cancellation or expiry happens before a valid response arrives
- **THEN** the outcome is ambiguous, the hold stays active, and FinOps attempts to record the allocated attempt
- **AND** caller cancellation stops the send loop and releases admission capacity on exit

#### Scenario: PI-27 Cancellation follows a validated response

- **WHEN** a valid response arrives before the stop takes effect
- **THEN** FinOps records that response under the evidence rules instead of treating it as ambiguous
- **AND** evidence recording has a separate short transaction timeout

### Requirement: Guarded evidence recording preserves the financial boundary

FinOps SHALL record validated observations in a separate short transaction under the current locked Payment version and existing revision rules. An ambiguity SHALL use its allocated attempt. A failed evidence write SHALL cause no additional send. Submission and observation recording SHALL leave holds and booked effects intact.

#### Scenario: PI-28 Payment version changes while HTTP is in flight

- **WHEN** a response arrives after the Payment version changed
- **THEN** the evidence transaction checks the current locked state and applies a valid newer revision when allowed by the existing guards

#### Scenario: PI-29 A duplicate, stale, or contradictory observation arrives

- **WHEN** a duplicate snapshot, stale or conflicting revision, or duplicate or older ambiguity is submitted to the guarded recording operation
- **THEN** the existing no-op or rejection rules preserve confirmed evidence, lifecycle, version, and timestamps as applicable

#### Scenario: PI-30 An ambiguity follows confirmed evidence

- **WHEN** a valid allocated attempt is recorded as ambiguous after earlier confirmed evidence, or while its own execution remains unknown
- **THEN** the latest ambiguity is recorded by attempt number without replacing confirmed evidence, and no provider revision is inferred

#### Scenario: PI-31 Evidence recording fails or times out

- **WHEN** recording a snapshot or ambiguity fails or its commit cannot be confirmed
- **THEN** FinOps surfaces the storage failure or uncertainty and sends no further submission as a consequence
- **AND** the durable attempt and hold remain available to Phase 5.5

#### Scenario: PI-32 The runtime tries to bypass financial and observation boundaries

- **WHEN** the ordinary role attempts direct Payment or hold mutation, or attempts to record ambiguity for an unallocated attempt
- **THEN** PostgreSQL rejects the write
- **AND** valid terminal snapshots update evidence only, leaving lifecycle at `SUBMISSION_STARTED` with its active hold and unchanged journal, projections, and outbox

#### Scenario: PI-33 Operational outcomes are observable

- **WHEN** admission rejects a call, a deadline or cancellation stops it, a retry occurs, or evidence storage fails
- **THEN** FinOps reports the applicable bounded outcome without logging credentials or raw provider payloads
