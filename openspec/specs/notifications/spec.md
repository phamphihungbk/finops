# Notifications Specification

## Purpose

Persist one internal simulated notification for each qualifying transfer completion event. Preserve durable deduplication, independent partition recovery, and audited operator replay within the Notifications boundary.

## Requirements

### Requirement: Notifications consumes the existing trusted event independently

Notifications SHALL consume strict `TransferCompleted` v1 from the existing topic with its own stable logical identity, Kafka group and principal, and restricted PostgreSQL role. It SHALL derive a recipient-free effect only from the event. Kafka ACLs SHALL limit Notifications to authorized reads and preserve the approved publisher's exclusive runtime write authority.

#### Scenario: NT-01 Both independent groups receive a published transfer event

- **WHEN** the approved outbox publisher publishes a committed completion while both consumers are enabled
- **THEN** each consumer processes the record in its own group and commits its own effect from the same event

#### Scenario: NT-02 Broker authorization separates runtime identities

- **WHEN** the authenticated Notifications principal reads the configured topic with its own group and attempts a topic write or use of the Transfer Completion group
- **THEN** the permitted read succeeds and the broker rejects the unauthorized operations

#### Scenario: NT-03 Database authorization separates consumer storage

- **WHEN** the Notifications runtime attempts direct table writes, access to financial or Transfer Completion data, or invocation of their guarded operations
- **THEN** PostgreSQL denies access and the supported Notifications processing and quarantine operations remain callable

#### Scenario: NT-04 Unsupported events use the existing strict v1 boundary

- **WHEN** the source record has malformed JSON, unknown fields, an unsupported type or version, or a key that differs from the canonical transfer ID
- **THEN** no notification or receipt is created and the original record follows permanent-failure quarantine

### Requirement: Notifications can be enabled and rolled back independently

Notifications SHALL default to disabled and require explicit broker, topic, distinct group, and Kafka and PostgreSQL credentials when enabled. It SHALL use the provisioned topic without auto-creation. Applying its migration and disabling or reenabling its consumer SHALL preserve the outbox, financial writes, existing consumers, Notifications offsets, and Notifications PostgreSQL state.

#### Scenario: NT-05 FinOps starts with Notifications disabled

- **WHEN** Notifications and the existing Kafka delivery feature are disabled and Kafka is absent
- **THEN** FinOps starts without Kafka workers and transfer writes can continue under the existing outbox contract

#### Scenario: NT-06 Enabled Notifications requires explicit valid settings

- **WHEN** Notifications is enabled with missing required settings, a group that collides with the configured Transfer Completion group, or an unprovisioned topic
- **THEN** invalid settings are rejected, and an unavailable topic does not cause automatic topic creation or offset advancement

#### Scenario: NT-07 Notifications rolls out independently

- **WHEN** the Notifications migration and grants are applied with Notifications disabled and the configured Notifications instance is subsequently enabled
- **THEN** transfer writes, existing publication, and Transfer Completion can continue, and Notifications starts from its own group position

#### Scenario: NT-08 Notifications rolls back and resumes independently

- **WHEN** Notifications is disabled and later restarted
- **THEN** its PostgreSQL state and offsets are preserved and its valid offsets resume while transfer writes and existing delivery continue

### Requirement: Receipts and immutable notifications commit atomically

PostgreSQL SHALL atomically commit the receipt and immutable notification through guarded operations. Receipts SHALL be keyed by logical consumer and event ID across Kafka positions. Notifications SHALL be keyed by event ID with a unique transfer ID. Exact logical duplicates SHALL preserve the original row and timestamp. Receipts and notifications SHALL have no automatic expiry.

#### Scenario: NT-09 A new validated completion creates the simulated effect

- **WHEN** a qualifying record is processed for the first time
- **THEN** one receipt and one notification commit together with the event ID, transfer ID, original occurrence instant, and PostgreSQL-generated recording instant

#### Scenario: NT-10 Exact logical duplicates preserve the original effect

- **WHEN** a record with the same validated terms is received again, including an equivalent JSON representation or a different Kafka position
- **THEN** it succeeds as a duplicate with one receipt and one notification and the original recording time

#### Scenario: NT-11 An event ID is reused with changed validated terms

- **WHEN** a record reuses a committed event ID with a changed transfer ID or occurrence instant
- **THEN** the original effect remains unchanged and the conflicting record fails permanently

#### Scenario: NT-12 A transfer ID is reused under a different event ID

- **WHEN** a second event ID names a transfer that already has a notification
- **THEN** any provisional receipt rolls back, the original notification remains unchanged, and the conflicting record fails permanently

#### Scenario: NT-13 Competing attempts reach the same notification identity

- **WHEN** two database attempts overlap for equivalent events
- **THEN** one receipt and one notification commit and the other attempt succeeds as a duplicate

#### Scenario: NT-14 Competing attempts have different event IDs for one transfer

- **WHEN** two database attempts overlap with different event IDs for the same transfer
- **THEN** only one event commits a receipt and notification and the other fails permanently without retaining a provisional receipt

### Requirement: Notifications offsets follow durable processing and recover by partition

Notifications SHALL use synchronous container-managed per-record offset commits after successful processing or matching durable quarantine, with auto-commit and assignment-time commits disabled. A partition without a Notifications offset SHALL start at the earliest retained record. A valid committed position SHALL resume. A known offset gap SHALL block the affected partition.

#### Scenario: NT-15 A partition has no committed Notifications offset

- **WHEN** Notifications first receives a partition assignment without a prior committed position
- **THEN** it starts at the earliest retained record, including events published before Notifications activation

#### Scenario: NT-16 A partition has a valid committed Notifications offset

- **WHEN** the consumer restarts or ownership changes and the committed position is still valid
- **THEN** processing resumes at that position without an assignment-time offset commit

#### Scenario: NT-17 A known Notifications offset is out of range

- **WHEN** the broker reports an out-of-range committed position
- **THEN** that partition remains blocked with its position unchanged while other partitions and Transfer Completion continue

#### Scenario: NT-18 A processing attempt fails before database commit

- **WHEN** a deterministic failure interrupts provisional effect writes
- **THEN** neither receipt nor notification is visible, the offset stays pending, and a later successful attempt commits one effect

#### Scenario: NT-19 An effect commits before the offset acknowledgment fails

- **WHEN** a failure, shutdown, or rebalance interrupts acknowledgment after the PostgreSQL commit
- **THEN** a subsequent delivery finds the original durable effect, creates no duplicate, and can acknowledge the record

### Requirement: Notifications retries isolate the affected partition

Notifications SHALL retry recognized transient failures after the previous attempt finishes. The retry burst and slower probes SHALL use configurable delays with jitter. Counters and timers SHALL belong to the current partition owner. Authorization and unclassified failures SHALL stay blocked until corrected. Healthy partitions and Transfer Completion SHALL continue independently.

#### Scenario: NT-20 A transient dependency failure exhausts the initial burst

- **WHEN** a recognized dependency failure persists through the initial retry burst
- **THEN** only the affected partition waits for slower probes and its position advances only after processing recovers

#### Scenario: NT-21 Partition ownership changes during retry backoff

- **WHEN** an owner loses the partition during a pending retry or a new instance starts
- **THEN** the old timer is discarded and the new owner can begin a fresh burst with a jittered first retry from the committed position

#### Scenario: NT-22 A dependency failure lacks a safe retry classification

- **WHEN** missing authorization, invalid configuration, or an unclassified failure prevents processing
- **THEN** the partition stays blocked with diagnostics and the record is neither quarantined as poison nor acknowledged

#### Scenario: NT-23 Notifications shuts down with work in flight

- **WHEN** bounded shutdown starts before record handling finishes
- **THEN** the consumer stops taking new records and unfinished work remains recoverable through Kafka redelivery

### Requirement: Permanent failures commit Notifications quarantine before acknowledgment

Notifications SHALL keep an independent durable quarantine keyed by logical consumer, Kafka cluster and topic identity, partition, and offset. It SHALL store original key and value bytes and a sanitized failure classification, retain entries without a TTL, and restrict raw record access. Reuse SHALL require matching original bytes. An unresolved dependency or source mismatch SHALL block the partition.

#### Scenario: NT-24 A permanent record failure commits to quarantine

- **WHEN** strict validation or an identity conflict classifies a record as permanently invalid
- **THEN** provisional effects roll back, durable quarantine retains the original record and reason, and the offset advances only after quarantine commits

#### Scenario: NT-25 Quarantine persistence or commit confirmation fails

- **WHEN** the quarantine transaction fails or its commit outcome is uncertain
- **THEN** the offset stays pending until matching durable quarantine can be verified

#### Scenario: NT-26 A quarantined record returns after its offset commit was interrupted

- **WHEN** Kafka redelivers the original record at the same source identity
- **THEN** matching bytes reuse the existing entry and the offset can advance without a second quarantine row or notification

#### Scenario: NT-27 A source identity returns with different bytes

- **WHEN** a record matches the stored source identity but changes the original key or value bytes
- **THEN** the affected partition remains blocked and the original quarantine entry and offset are preserved

#### Scenario: NT-28 The two consumers quarantine the same source record

- **WHEN** the same source record is permanently invalid for both logical consumers
- **THEN** each has its own quarantine and offset decision, with independent resolution and replay authority

### Requirement: Operators replay one original Notifications record with a durable audit

The CLI SHALL replay only the stored original through normal Notifications processing under a separate permission. PostgreSQL SHALL audit the authenticated login, reason, and outcome without expiry. Only one replay per entry may be active. Success or exact duplicate SHALL resolve the entry atomically with the effect and audit. Replay SHALL preserve live group offsets.

#### Scenario: NT-29 Replay applies the original notification effect

- **WHEN** an authorized operator replays one eligible original record that can now be processed
- **THEN** the notification, receipt, quarantine resolution, and successful audit commit atomically without changing any live offset

#### Scenario: NT-30 Replay encounters an already committed exact effect

- **WHEN** the original record now matches a committed notification exactly
- **THEN** the original row and timestamp are preserved, the entry is resolved, and the audit records the duplicate result

#### Scenario: NT-31 Replay encounters a continuing permanent failure

- **WHEN** the stored original still fails strict validation or conflicts with a committed effect
- **THEN** the outcome is audited, the entry stays unresolved, and committed effects and live offsets stay intact

#### Scenario: NT-32 Two replay requests overlap

- **WHEN** a second request targets an entry with an active replay
- **THEN** it returns `REPLAY_IN_PROGRESS` immediately, audits the rejection, and performs no additional processing

#### Scenario: NT-33 A replay session disconnects before it can commit

- **WHEN** the replay owner disconnects before committing an effect
- **THEN** the attempt is marked interrupted only after that owner can no longer commit, and replay requires a fresh authorized request

#### Scenario: NT-34 An operator loses the response after a replay commit

- **WHEN** the replay and its outcome commit but the response is lost
- **THEN** the committed outcome and resolution are preserved, and a subsequent request is audited without applying the effect again

#### Scenario: NT-35 Replay callers attempt to cross the authority boundary

- **WHEN** a caller lacks Notifications replay permission, submits replacement data or actor identity, or targets the other consumer's entry with a Notifications permission
- **THEN** the caller cannot override the original bytes, authenticated audit attribution, or consumer-specific authority

### Requirement: Operations expose consumer-specific diagnostics without changing offsets

Notifications SHALL expose consumer-specific Actuator metrics and read-only CLI diagnostics for partition state, offset gaps, quarantine, and replay. Routine diagnostic output SHALL exclude raw record bytes. The CLI SHALL leave offset resets to the separate broker-admin procedure. PostgreSQL retention SHALL be independent of environment-managed Kafka topic retention.

#### Scenario: NT-36 Operators inspect Notifications and Transfer Completion independently

- **WHEN** the groups have different blocked partitions, offset gaps, quarantine entries, or replay outcomes
- **THEN** metrics and diagnostics distinguish the consumers and report the applicable partition positions and sanitized outcomes without returning raw record bytes

#### Scenario: NT-37 An operator inspects an offset gap

- **WHEN** the CLI diagnoses a Notifications offset gap
- **THEN** it reports the gap without mutating group offsets, releasing that partition, or changing the other group's state

#### Scenario: NT-38 Kafka retention removes an old source record

- **WHEN** the broker no longer retains the source record and the application restarts
- **THEN** PostgreSQL still retains committed notifications, receipts, quarantine originals, and replay audit history under their existing access controls
