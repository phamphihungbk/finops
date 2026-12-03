# transactional-outbox Specification

## Purpose

Record transfer completion durably with the financial transaction and make eligible events available for recoverable, fenced delivery claims.

## Requirements

### Requirement: New internal transfers commit with one completion event

Each internal transfer inserted after cutover SHALL commit with exactly one immutable `TransferCompleted` v1 event. The event SHALL match the transfer's expected event ID, transfer ID, and stored completion timestamp. PostgreSQL SHALL enforce this relationship for permitted SQL writes. The event and financial effects SHALL share one commit.

#### Scenario: An internal transfer completes

- **WHEN** a new internal transfer commits
- **THEN** the transfer, sealed journal, postings, balance changes, replay binding when present, and one pending event are visible together
- **AND** the event contains exactly `eventId`, `eventType`, `schemaVersion`, `transferId`, and `occurredAt`, with type `TransferCompleted`, version `1`, and `occurredAt` equal to the stored transfer completion instant

#### Scenario: A permitted SQL writer omits or mismatches the event

- **WHEN** a new transfer would commit with no expected event ID or without the event matching its expected ID, type, version, transfer, and completion instant
- **THEN** PostgreSQL rejects the write and none of its transfer, replay, ledger, projection, or outbox changes commit

#### Scenario: A permitted SQL writer inserts an orphan or duplicate event

- **WHEN** a permitted SQL writer attempts an event without a matching transfer or a second event for the same transfer
- **THEN** PostgreSQL rejects the write and preserves existing committed events

#### Scenario: A financial attempt aborts

- **WHEN** a fault aborts an attempt during event insertion or after the pending event has been written
- **THEN** no transfer, replay binding, journal, posting, projection change, or event from that attempt is visible to an independent session
- **AND** if the existing confirmed-abort policy permits a fresh attempt and it succeeds, exactly one financial effect and one event commit

#### Scenario: An operation produces no new transfer

- **WHEN** transfer creation is rejected or replays an earlier success, or funding or a reversal completes
- **THEN** the operation appends no completion event

### Requirement: Cutover excludes historical transfers

The outbox cutover SHALL apply after transfer writes pause and in-flight writes drain. Existing transfers SHALL keep their history and replay behavior. They SHALL receive no backfill and SHALL remain ineligible for a completion event.

#### Scenario: The database upgrades with existing transfers

- **WHEN** the migration is applied to a database with committed transfers and transfer writes resume on the outbox-capable version
- **THEN** historical records and any replay bindings are preserved without events
- **AND** new transfers require their matching events even if their recorded completion time predates cutover

#### Scenario: A writer attempts to attach an event to a historical transfer

- **WHEN** permitted SQL attempts to append a completion event for a pre-cutover transfer
- **THEN** PostgreSQL rejects the event and leaves the historical transfer unchanged

### Requirement: Claims are bounded, ordered by recording time, and recoverable

A claim SHALL accept an integer batch size from 1 through 100 and a lease from 1 second through 5 minutes. It SHALL claim only committed events and prefer eligible, unlocked rows in ascending database recording timestamp and event ID order. A successful claim SHALL assign a fresh token and a database-timed expiry, count one attempt, and persist the next eligible time in the same commit. Claim order carries no delivery-order guarantee.

#### Scenario: Claim arguments are outside the allowed bounds

- **WHEN** a worker supplies an invalid batch size or lease to the PostgreSQL claim operation
- **THEN** the claim is rejected before any row changes

#### Scenario: Workers claim concurrently

- **WHEN** competing workers claim pending or expired events
- **THEN** each claims at most its requested batch size in the specified order among available, unlocked rows
- **AND** their current claims are disjoint, and a claim returns an empty batch if no eligible unlocked rows are available

#### Scenario: A worker tries to claim an event before its transfer commits

- **WHEN** a worker attempts to claim an event whose transfer transaction has not committed, including calling the claim operation from that writer transaction through permitted SQL
- **THEN** the event remains pending and is unavailable for claim until the transfer commits

#### Scenario: A worker abandons a committed claim

- **WHEN** a claimed event reaches its lease deadline without acknowledgment
- **THEN** it is eligible for reclaim only after the retry delay has also elapsed and it remains unpublished and unparked, with a fresh token and deadline and the same event ID and contents
- **AND** until both deadlines have elapsed it remains unavailable to other claimers

### Requirement: Acknowledgment fences expired and superseded claims

Acknowledgment SHALL change an event only when its current token matches and database time is strictly before expiry when checked under the event row lock. Success SHALL record publication time, clear the lease, and return `ACKNOWLEDGED`. Acknowledged events SHALL be retained and remain ineligible for claims.

#### Scenario: A worker acknowledges a valid lease

- **WHEN** the worker acknowledges with the current unexpired token
- **THEN** the event becomes acknowledged once and retains its immutable fields and recording timestamp

#### Scenario: A worker acknowledges without a current lease

- **WHEN** the token is stale or mismatched, the event is missing or unclaimed, the lease expires before or at the locked check, or the event is already acknowledged
- **THEN** acknowledgment returns `NOT_CURRENT_CLAIM` and leaves state unchanged
- **AND** an expired unacknowledged event stays recoverable under the retry eligibility and parking rules and an acknowledged event stays ineligible

### Requirement: Worker operations own transactions and restrict state writes

The application claim and acknowledgment entry points SHALL reject ambient transactions, each own a short Read Committed transaction, and return results only after commit. The runtime role SHALL access claim, acknowledgment, and parking through guarded PostgreSQL operations. Direct outbox state updates, deletes, and truncation SHALL be denied.

#### Scenario: A worker joins an ambient transaction or its operation rolls back

- **WHEN** an application caller invokes claim or acknowledgment inside an ambient transaction, or the operation's own commit fails
- **THEN** it returns no successful result and leaves no state change from the operation

#### Scenario: The runtime role attempts to bypass guarded operations

- **WHEN** the restricted runtime role attempts to change delivery state directly, mutate event data, delete an event, or truncate the outbox
- **THEN** PostgreSQL denies that action
- **AND** the role can append pending events and run only its authorized guarded delivery operations through its prescribed access paths

#### Scenario: The application runs in Phase 4.1

- **WHEN** transfers commit during normal operation
- **THEN** the application records pending events without starting production polling, publication, cleanup, or replay

### Requirement: Publisher retries follow the event across workers

Each committed claim SHALL consume one attempt and persist the retry schedule before sending. Publisher retries SHALL use configurable delays with jitter. Outages and uncertain sends SHALL remain recoverable with the original event ID and contents after lease expiry and retry eligibility. Acknowledgment SHALL still require confirmed Kafka success under the current lease.

#### Scenario: The publisher crashes without recording a send outcome

- **WHEN** a publisher crashes after committing the claim, whether before sending or after Kafka may have accepted the record
- **THEN** the committed attempt and retry deadline survive, and another instance retries only once both deadlines have elapsed
- **AND** any later publication uses the same event ID and contents

#### Scenario: Broker outage persists after the retry burst

- **WHEN** broker outage or uncertain delivery lasts through the default three total attempts, with retry delays of about 30 and 60 seconds
- **THEN** slower probes continue at about two minutes by default, based on the configured policy with jitter, without marking the event published or bypassing either deadline

#### Scenario: A shared configuration failure prevents publication

- **WHEN** an authorization failure or missing provisioned topic prevents publication across events
- **THEN** the publisher reports and pauses for correction, retaining unpublished backlog without classifying the individual events as permanently failed

### Requirement: Permanent publication failures can be parked and released

Only the current, unexpired lease holder SHALL park a publication for a confirmed event-specific permanent failure. Only an authenticated operator with release permission SHALL release one parked unpublished event with an audited reason. Release SHALL preserve event identity and contents and return the event to the normal guarded claim path.

#### Scenario: A current worker parks an event-specific failure

- **WHEN** a worker classifies a confirmed failure as permanent for the event and holds its current unexpired claim
- **THEN** the guarded operation records the parked reason and excludes the event from claims without marking it published

#### Scenario: A stale worker attempts to change publication state

- **WHEN** an expired or superseded worker attempts to park or acknowledge an event
- **THEN** the operation leaves the event and current attempt unchanged

#### Scenario: An operator releases a parked publication

- **WHEN** an authorized operator releases one parked unpublished event with a reason
- **THEN** the release and audit commit together, preserving the prior attempt count and parked reason and starting a fresh three-attempt burst
- **AND** the normal publisher alone claims the original event under a fresh token once the existing deadlines allow it

#### Scenario: Concurrent or unauthorized releases cannot bypass eligibility

- **WHEN** another caller races the same release, lacks release permission, or targets an event that is not parked and unpublished
- **THEN** at most one valid release commits and no caller can publish, mutate event contents, or bypass the guarded claim path
