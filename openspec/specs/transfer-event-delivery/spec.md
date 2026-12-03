# transfer-event-delivery Specification

## Purpose

Deliver committed transfer completion events from the transactional outbox through Kafka and apply an idempotent consumer-owned PostgreSQL effect.

## Requirements

### Requirement: Kafka delivery requires explicit activation and provisioning

One activation flag SHALL enable both publisher and consumer and default to disabled. Enabled delivery SHALL require explicit broker, topic, and consumer-group settings. The configured topic SHALL be provisioned explicitly with a partition count fixed for this phase. Production partition sizing and Kafka retention are environment decisions.

#### Scenario: Kafka delivery is disabled

- **WHEN** FinOps starts with delivery disabled and Kafka is absent
- **THEN** FinOps starts without Kafka workers and new transfers continue committing pending events under the outbox contract

#### Scenario: Enabled delivery is missing required settings or its topic

- **WHEN** Kafka delivery is enabled without the required settings or against an unprovisioned topic
- **THEN** incomplete settings are rejected, and an unavailable topic does not cause automatic topic creation or outbox acknowledgment

### Requirement: Kafka enforces the topic trust boundary

The publisher and consumer SHALL authenticate as separate identities. Broker authorization SHALL restrict client writes to the approved publisher on the configured topic. The consumer SHALL be authorized to read that topic and use its configured group. Provisioning SHALL use separate administration credentials.

#### Scenario: Approved clients use the configured topic

- **WHEN** the approved publisher sends a record and the authenticated consumer reads it in its configured group
- **THEN** the broker accepts the permitted operations

#### Scenario: A client lacks topic write authority

- **WHEN** a client without valid credentials or an authenticated identity without write authority attempts to publish, including the consumer identity
- **THEN** the broker rejects the operation and no record is appended

### Requirement: Delivery preserves the strict v1 event and partition key

The publisher SHALL send a UTF-8 JSON object with exactly `eventId`, `eventType`, `schemaVersion`, `transferId`, and `occurredAt`. UUID values SHALL be strings, `eventType` SHALL be `TransferCompleted`, `schemaVersion` SHALL be integer `1`, and `occurredAt` SHALL preserve the outbox instant. The key SHALL be the canonical UUID string of `transferId`. Schema changes SHALL use an explicit version.

#### Scenario: A completion event is published

- **WHEN** the publisher sends a claimed event
- **THEN** the JSON contains only the five event fields with exact values, the timestamp is emitted in UTC ISO 8601 form, and the Kafka key equals the canonical transfer UUID

#### Scenario: A record violates schema or semantics

- **WHEN** the consumer receives malformed data, duplicate or unknown fields, missing fields, invalid field values, an unsupported event type or version, or a missing or mismatched key
- **THEN** validation fails before consumer database processing and the listener advances only after durable quarantine succeeds

#### Scenario: Concurrent publishers change arrival order

- **WHEN** multiple publishers publish records or repeat an event after lease expiry
- **THEN** copies for a transfer use the same key and partition under the fixed topic layout
- **AND** the consumer handles records in Kafka partition log order without assuming transfer commit order or account-wide delivery order

### Requirement: Broker acknowledgment drives outbox publication

Each application instance SHALL claim one eligible event at a time and send outside a database transaction. Enabled configuration SHALL require `acks=all`, producer idempotence, and a lease that exceeds maximum send blocking, delivery timeout, and the acknowledgment margin. The publisher SHALL acknowledge the current lease in PostgreSQL only after confirmed broker success.

#### Scenario: Publisher settings violate the delivery budget

- **WHEN** enabled settings weaken producer acknowledgment, disable idempotence, or fail the lease budget
- **THEN** the application rejects the configuration before starting Kafka workers

#### Scenario: The broker confirms a send during a current lease

- **WHEN** Kafka confirms the send and PostgreSQL accepts the lease token before expiry
- **THEN** acknowledgment commits in a separate transaction, leaving the event published and ineligible for further claims

#### Scenario: Delivery or acknowledgment is uncertain or incomplete

- **WHEN** a send fails or is uncertain, the publisher fails after Kafka accepts the record but before PostgreSQL acknowledgment commits, or acknowledgment arrives too late
- **THEN** the event remains unpublished and recoverable after lease expiry and the durable retry delay, unless already acknowledged under a valid lease
- **AND** any later publication uses the same event ID and contents

### Requirement: Consumer receipts and projections commit atomically

The consumer SHALL derive its projection only from validated event fields and persist a receipt unique on `(consumer_name, event_id)` and one completion projection per `transferId` in one PostgreSQL transaction. The logical consumer name SHALL stay independent of Kafka group configuration. The consumer role SHALL read and insert these tables and use guarded quarantine operations. Receipts and projections SHALL have no TTL.

#### Scenario: The first delivery succeeds

- **WHEN** the consumer processes a valid new completion event
- **THEN** one receipt and one projection with the originating event ID and occurrence instant commit together
- **AND** processing uses no Transfer, Ledger, or Outbox lookup or financial write

#### Scenario: The projection write fails after the receipt insert

- **WHEN** the projection fails to persist after inserting the receipt
- **THEN** the transaction rolls back both writes and the listener leaves the offset blocked during dependency failure

#### Scenario: A delivery is an exact logical duplicate

- **WHEN** the consumer receives the same event ID with equal validated field values
- **THEN** it succeeds without changing the existing receipt or projection and can commit the offset
- **AND** equivalent JSON field order or timestamp representations do not create a second effect

#### Scenario: An event identity conflicts with the committed effect

- **WHEN** a record uses an existing event ID with different validated values, or a different event ID for a transfer already projected
- **THEN** processing fails without affecting committed rows, any provisional receipt rolls back, and the offset advances only after durable quarantine succeeds

#### Scenario: The consumer role attempts a disallowed database operation

- **WHEN** the consumer role attempts to read or write Transfer, Ledger, or Outbox data, or to change or delete existing receipts or projections
- **THEN** PostgreSQL denies access, and direct table access for the consumer role stays limited to reading and inserting its receipts and projections

### Requirement: The Kafka offset advances only after database success

The container SHALL synchronously commit the record offset after successful PostgreSQL processing or a durable quarantine decision. Auto-commit and assignment-time commits SHALL be disabled. A blocked record SHALL hold its source partition without preventing healthy partitions from progressing.

#### Scenario: A record completes database processing

- **WHEN** a new effect or exact duplicate completes successfully in PostgreSQL
- **THEN** the listener returns success and the container commits the record offset after that database transaction

#### Scenario: A rebalance interrupts the offset commit

- **WHEN** the database effect commits and the consumer loses the partition before the offset commits
- **THEN** the next owner can redeliver the record, preserve one effect, and advance the offset after a successful duplicate check

#### Scenario: A consumer receives a partition assignment

- **WHEN** a partition has a missing, valid committed, or known out-of-range offset
- **THEN** the consumer respectively seeks to the earliest retained record, resumes at the committed offset, or blocks only that partition and reports the range error
- **AND** assignment alone commits no offset

### Requirement: Shutdown preserves recoverability of unfinished delivery

Shutdown SHALL stop accepting new publisher and consumer work and allow bounded completion of work already in progress. Unfinished delivery SHALL recover through lease expiry or Kafka redelivery.

#### Scenario: Shutdown interrupts work in flight

- **WHEN** shutdown occurs with an unfinished send or consumer record
- **THEN** the application stops taking new work, preserves the existing publication and offset commit rules, and exits within its shutdown budget
- **AND** an unacknowledged event remains eligible for expiry recovery and a record without a committed offset remains eligible for redelivery

### Requirement: Consumer retries isolate the affected partition

Recognized transient failures SHALL retry the same record in the affected partition after the previous attempt finishes. The retry burst and slower probe schedule SHALL use configurable delays with jitter. Counters and timers SHALL belong to the current partition owner. Dependency failure SHALL leave the failed offset blocked until recovery.

#### Scenario: A transient record failure delays only its partition

- **WHEN** a recognized transient dependency failure interrupts processing
- **THEN** the failed record is retried in a fresh transaction after backoff, later records in that partition wait, and healthy partitions continue

#### Scenario: The consumer exhausts its initial retry burst

- **WHEN** a recognized transient failure lasts through the default three total attempts, with retry delays of about one and two seconds
- **THEN** the partition probes at the slower configurable cadence, about 30 seconds by default, with jitter and no offset advance until the record succeeds

#### Scenario: Consumer ownership changes during backoff

- **WHEN** a partition is revoked, reassigned, or recovered after restart before the failed offset commits
- **THEN** the prior owner discards its pending timer and the new owner can start a fresh burst with a jittered first retry from the committed position

#### Scenario: A dependency failure lacks a safe automatic retry classification

- **WHEN** processing encounters an authorization or configuration failure, an unclassified error, or a known offset gap
- **THEN** the partition remains blocked with diagnostics and healthy partitions continue
- **AND** the CLI reports offset gaps without resetting offsets

### Requirement: Permanent consumer failures are quarantined before offset advancement

Malformed or unsupported records and both completion identity conflicts SHALL enter durable consumer-owned PostgreSQL quarantine. Quarantine SHALL retain source identity, original key and value, and a sanitized failure classification. Raw payload access SHALL be restricted, and quarantine and replay audits SHALL have no automatic expiry.

#### Scenario: A permanent record failure is quarantined

- **WHEN** record validation fails permanently or either completion identity conflict occurs
- **THEN** any provisional consumer effect rolls back, existing committed effects are preserved, and the original record and diagnostic reason commit to quarantine before the source offset advances automatically

#### Scenario: Quarantine cannot commit

- **WHEN** the quarantine transaction fails or its commit cannot be confirmed
- **THEN** the source offset stays blocked until matching durable quarantine is verified

#### Scenario: Quarantine commits before an offset commit is interrupted

- **WHEN** a record returns after its quarantine committed and its offset did not commit
- **THEN** the logical consumer, Kafka cluster and topic identity, partition, and offset identify the existing quarantine entry
- **AND** matching original key and value bytes reuse the entry and allow the offset to advance without reprocessing or creating a second entry

#### Scenario: Source identity matches but the original bytes differ

- **WHEN** the same source identity refers to different original key or value bytes
- **THEN** the partition is blocked, the mismatch is reported without exposing raw payload, and the existing quarantine and offset stay unchanged

### Requirement: Controlled consumer replay preserves the live stream and consumer effect

An authorized operator SHALL replay only one stored original record per request through the internal CLI. Replay SHALL use the normal validation and deduplicated consumer effect. It SHALL preserve live group offsets, restrict concurrent ownership, and audit the authenticated operator, reason, and outcome.

#### Scenario: Single-entry replay succeeds

- **WHEN** an authorized replay applies the consumer effect or confirms an exact duplicate
- **THEN** the outcome and resolution commit atomically with consumer processing and the live Kafka offsets remain unchanged

#### Scenario: Replay encounters a continuing record failure

- **WHEN** the original record remains invalid or conflicts with a committed effect
- **THEN** the attempt is audited, the entry remains unresolved, and committed effects stay unchanged

#### Scenario: A replay overlaps an active attempt

- **WHEN** a request targets an entry with an active replay
- **THEN** it returns `REPLAY_IN_PROGRESS` immediately, records the rejection, and performs no additional processing

#### Scenario: A replay is requested for a resolved entry

- **WHEN** an authorized request targets an entry already resolved by a successful or exact-duplicate replay
- **THEN** it returns `ALREADY_RESOLVED`, audits the request, and performs no additional processing

#### Scenario: Replay loses its worker or response

- **WHEN** the worker disappears before commit or after commit but before returning the result
- **THEN** any committed outcome is preserved, and an unfinished attempt is marked interrupted only after its former owner cannot write
- **AND** an interrupted attempt requires a new authorized, audited request and is never restarted automatically

#### Scenario: A caller attempts replay without permission

- **WHEN** a caller lacks replay permission, tries to supply a different actor, or supplies replacement record bytes
- **THEN** it cannot bypass authorization, authenticated audit attribution, or the stored original record boundary

### Requirement: Recovery exposes operational diagnostics

FinOps SHALL expose backlog and recovery metrics through Actuator and read-only diagnostics through the operator CLI. Diagnostic access SHALL be authorized and routine output SHALL exclude raw payloads. Metrics SHALL avoid per-event and per-offset labels.

#### Scenario: An operator investigates a delivery backlog

- **WHEN** pending and parked publications, blocked partitions, quarantined records, or replay attempts exist
- **THEN** metrics report backlog size, oldest unpublished age, blocked partitions and recovery outcomes, and the CLI shows authorized detail without changing recovery state or group offsets
