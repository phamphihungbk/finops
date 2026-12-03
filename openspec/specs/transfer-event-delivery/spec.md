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
- **THEN** validation fails before consumer database processing and the listener does not commit the failed offset

#### Scenario: Concurrent publishers change arrival order

- **WHEN** multiple publishers publish records or repeat an event after lease expiry
- **THEN** copies for a transfer use the same key and partition under the fixed topic layout
- **AND** the consumer handles records in Kafka partition log order without assuming transfer commit order or account-wide delivery order

### Requirement: Broker acknowledgment drives outbox publication

Each application instance SHALL claim one event at a time and send outside a database transaction. Enabled configuration SHALL require `acks=all`, producer idempotence, and a lease that exceeds maximum send blocking, delivery timeout, and the acknowledgment margin. The publisher SHALL acknowledge the current lease in PostgreSQL only after confirmed broker success.

#### Scenario: Publisher settings violate the delivery budget

- **WHEN** enabled settings weaken producer acknowledgment, disable idempotence, or fail the lease budget
- **THEN** the application rejects the configuration before starting Kafka workers

#### Scenario: The broker confirms a send during a current lease

- **WHEN** Kafka confirms the send and PostgreSQL accepts the lease token before expiry
- **THEN** acknowledgment commits in a separate transaction, leaving the event published and ineligible for further claims

#### Scenario: Delivery or acknowledgment is uncertain or incomplete

- **WHEN** a send fails or is uncertain, the publisher fails after Kafka accepts the record but before PostgreSQL acknowledgment commits, or acknowledgment arrives too late
- **THEN** the event remains recoverable through lease expiry unless already acknowledged under a valid lease
- **AND** any later publication uses the same event ID and contents

### Requirement: Consumer receipts and projections commit atomically

The consumer SHALL derive its projection only from validated event fields and persist a receipt unique on `(consumer_name, event_id)` and one completion projection per `transferId` in one PostgreSQL transaction. The logical consumer name SHALL stay independent of Kafka group configuration. The consumer role SHALL have read and insert access only to these two tables. Receipts and projections SHALL have no TTL.

#### Scenario: The first delivery succeeds

- **WHEN** the consumer processes a valid new completion event
- **THEN** one receipt and one projection with the originating event ID and occurrence instant commit together
- **AND** processing uses no Transfer, Ledger, or Outbox lookup or financial write

#### Scenario: The projection write fails after the receipt insert

- **WHEN** the projection fails to persist after inserting the receipt
- **THEN** the transaction rolls back both writes and the listener stops without advancing the failed offset

#### Scenario: A delivery is an exact logical duplicate

- **WHEN** the consumer receives the same event ID with equal validated field values
- **THEN** it succeeds without changing the existing receipt or projection and can commit the offset
- **AND** equivalent JSON field order or timestamp representations do not create a second effect

#### Scenario: An event identity conflicts with the committed effect

- **WHEN** a record uses an existing event ID with different validated values, or a different event ID for a transfer already projected
- **THEN** processing fails without affecting committed rows, any provisional receipt rolls back, and the failed offset remains unadvanced

#### Scenario: The consumer role attempts a disallowed database operation

- **WHEN** the consumer role attempts to read or write Transfer, Ledger, or Outbox data, or to change or delete existing receipts or projections
- **THEN** PostgreSQL denies access

### Requirement: The Kafka offset advances only after database success

The container SHALL commit each successful record offset synchronously after PostgreSQL processing succeeds. Auto-commit and assignment-time commits SHALL be disabled. The listener container SHALL stop on processing failure without advancing past the failed record. On assignment, a missing offset SHALL start at the earliest retained record, a valid committed offset SHALL resume, and a known out-of-range offset SHALL stop the listener.

#### Scenario: A record completes database processing

- **WHEN** a new effect or exact duplicate completes successfully in PostgreSQL
- **THEN** the listener returns success and the container commits the record offset after that database transaction

#### Scenario: A rebalance interrupts the offset commit

- **WHEN** the database effect commits and the consumer loses the partition before the offset commits
- **THEN** the next owner can redeliver the record, preserve one effect, and advance the offset after a successful duplicate check

#### Scenario: A consumer receives a partition assignment

- **WHEN** a partition has a missing, valid committed, or known out-of-range offset
- **THEN** the consumer respectively seeks to the earliest retained record, resumes at the committed offset, or stops and reports the range error
- **AND** assignment alone commits no offset

### Requirement: Shutdown preserves recoverability of unfinished delivery

Shutdown SHALL stop accepting new publisher and consumer work and allow bounded completion of work already in progress. Unfinished delivery SHALL recover through lease expiry or Kafka redelivery.

#### Scenario: Shutdown interrupts work in flight

- **WHEN** shutdown occurs with an unfinished send or consumer record
- **THEN** the application stops taking new work, preserves the existing publication and offset commit rules, and exits within its shutdown budget
- **AND** an unacknowledged event remains eligible for expiry recovery and a record without a committed offset remains eligible for redelivery
