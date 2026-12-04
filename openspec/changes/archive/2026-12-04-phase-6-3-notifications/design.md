# Phase 6.3 design — Notifications

## Context

A new internal transfer commits its sealed financial effect and one immutable `TransferCompleted` v1 outbox event. Kafka publication uses the existing claim, send, and acknowledgment boundary. Transfer Completion consumes the published record into its own receipt and projection and has partition recovery, quarantine, and audited replay. There are five event fields and no recipient, account, or amount. These boundaries come from [ADR 0003](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md), [ADR 0013](../../../../docs/adr/0013-transactional-outbox.md), [ADR 0014](../../../../docs/adr/0014-kafka-transfer-event-delivery.md), and [ADR 0015](../../../../docs/adr/0015-event-failure-recovery.md).

## Goals / Non-Goals

**Goals**

- Persist one completed simulated notification from the validated event with durable, atomic deduplication.
- Keep group offsets, database access, quarantine, replay, and failure handling independent for both consumers.
- Share delivery mechanics, preserve Transfer Completion behavior, and verify both paths against real infrastructure.

**Non-goals**

- Customer addressing, delivery channels, external sends, customer-facing APIs, financial lookups, historical database backfill, and additional event types.
- Changes to financial writes, event schema, outbox records, publication retries, topic partitioning, or operator offset resets.

## Decisions

### Consumer identity and shared Kotlin boundary

Keep the existing topic and strict codec in [eventdelivery](../../../../src/main/kotlin/com/finops/eventdelivery/TransferCompletedV1.kt). Use a stable Notifications logical identity and its own configured Kafka group, authenticated Kafka principal, and PostgreSQL login and pool. The logical identity belongs to receipt and quarantine semantics and survives a group change. The Kafka group belongs to offset and partition ownership. Multiple Notifications instances share their group and logical identity. Notifications has no dependency on Transfer, Ledger, Outbox, or Transfer Completion storage.

Extract only the Kafka mechanics both consumers need from the current [listener](../../../../src/main/kotlin/com/finops/transfercompletion/internal/TransferCompletionListener.kt) and [partition recovery](../../../../src/main/kotlin/com/finops/eventdelivery/PartitionRecovery.kt). Share strict decoding, record acknowledgment settings, source identity and assignment handling, partition retry and shutdown mechanics. Keep processing, quarantine persistence, replay commands, and database credentials consumer-specific. Keep failure classification precise so storage and authorization failures cannot be discarded as invalid records. Preserve existing Transfer Completion settings, diagnostics, and semantics when extracting the shared code.

Authorize the Notifications Kafka principal for the configured topic and its group, with metadata access for cluster and topic identity. The broker grants append authority to the existing approved publisher. Kafka ACLs and schema validation establish who may publish and what records are well formed. Financial origin depends on the transactional outbox and trusted publisher. Verify the ACL boundary on an authenticated broker.

### Immutable effect, transaction, and database grants

Use Notifications-owned tables and guarded PostgreSQL operations. The receipt key is the stable logical consumer and event ID. The notification row has `event_id` as its primary key, unique `transfer_id`, the event's `occurred_at`, and database-generated `recorded_at`. There is no separate send or mutable delivery state. Retain both tables without a TTL, independent of broker retention.

A live call owns a short Read Committed transaction on the Notifications data source. Use PostgreSQL uniqueness and acquire the receipt identity before inserting the notification. Consult the committed winner on a conflicting insert so a concurrent duplicate can return successfully. Compare validated terms, including transfer ID and occurrence instant for a known event ID. An exact duplicate leaves the row and recording time intact. A changed event or a different event ID for a committed transfer raises a typed permanent failure and rolls back any provisional receipt. A failure during either write rolls back the pair. The database guard is the effect boundary for live and replay callers.

Separate migration ownership, live-runtime permissions, replay permissions, and diagnostic permissions. Grant the runtime execute on its live effect and quarantine operations and deny direct table writes, financial table access, Transfer Completion storage access, and cross-consumer guarded operations. Replay obtains the original bytes through the replay boundary. Keep raw records unavailable to routine diagnostics.

### Offsets, retry, and quarantine

Use synchronous container-managed per-record offset commits, with automatic and assignment-time commits disabled. Return successfully only after an owned database transaction commits an effect or matching quarantine. An uncertain database result holds the offset until redelivery verifies the durable effect or quarantine. A crash or failed Kafka acknowledgment after commit is recovered through the corresponding duplicate path.

Start a partition without a committed Notifications position at its earliest retained record. Resume valid positions and block known out-of-range partitions, leaving broker-admin resets outside the CLI. Keep retry counters and timers with the assigned partition owner. Use the existing recovery defaults for the bounded burst and slower probes with jitter, configurable for Notifications. Revoke local timers on reassignment. Transient dependency failure holds the offset through probes. Authorization, unclassified failures, and known gaps remain blocked for investigation. Bounded shutdown stops new records and leaves unfinished work recoverable through Kafka redelivery.

Roll back any provisional effect before quarantining a permanent failure. Store logical consumer, Kafka cluster/topic identity, partition, offset, original key and value, and sanitized failure classification in Notifications-owned quarantine. Commit before the listener returns success. Redelivery uses a committed entry only if original bytes match. A mismatch preserves the entry and blocks the partition. Transfer Completion makes its own independent decision even if it reads the same Kafka coordinates. Retain quarantine and replay audits without automatic expiry.

### Audited replay and operational visibility

Extend the existing internal recovery CLI with explicit Notifications selection and separate permission for Notifications replay. Keep the existing Transfer Completion command behavior. One request addresses one Notifications quarantine entry with an operator reason. Derive actor from the authenticated database login. Read the stored original key and value and run the same strict codec and Notifications effect. No replacement record, publication, or Kafka consumer offset operation participates.

Follow the existing [session-guarded replay model](../../../../src/main/resources/db/migration/V12__operator_recovery.sql) within the Notifications boundary. Use a consumer-scoped per-entry guard and a durable attempt audit. An overlapping request immediately records and returns `REPLAY_IN_PROGRESS`. The final transaction verifies replay authority and commits the notification effect or exact duplicate, quarantine resolution, and successful audit together. A continuing permanent failure leaves the entry unresolved and records the outcome. Preserve committed outcomes on response loss. A disconnected attempt can become interrupted only once the old session can no longer commit. Require a fresh authorized request to try again.

Expose consumer-specific partition and recovery metrics in Actuator and read-only CLI views of offsets, quarantine, and replay using sanitized classifications. Keep raw records and credentials out of routine output and keep offset resets in the broker-admin procedure.

### Rollout, verification, and documentation

Introduce a separate default-off Notifications activation with explicit broker, topic, group, Kafka credentials, and PostgreSQL credentials. Use the already provisioned transfer topic. Reject collisions with the configured Transfer Completion group. Apply the forward migration and dedicated grants while Notifications is disabled. Start Notifications only after its broker ACLs are provisioned. Neither enabling nor disabling it requires pausing transfers or the outbox publisher. Disable it for rollback while preserving the database rows and group offsets. On reenabling, resume the valid position or block known gaps. Earliest-retained ingestion covers only the records the environment's Kafka retention still offers.

Use real authenticated Kafka and PostgreSQL Testcontainers with barriers and test-only fault points before database commit and after commit but before offset acknowledgment. Observe committed rows with independent sessions and inspect offsets via the broker. Exercise replay and live processing races, cross-principal capability separation, recovery after restart, both identity conflicts, and preservation of the publisher and Transfer Completion consumer during rollout. Rerun the existing Transfer Completion suite and Modulith checks after extracting shared mechanics. Map every Notifications scenario to observed evidence.

Propose a new Notifications ADR that extends the accepted event and recovery decisions. Update only the affected architecture sections, diagrams, Kafka runbook, phase evidence, progress, and learning material. Render affected diagrams and verify local links and implementation evidence before archive.

## Risks / Trade-offs

- Independent groups add another topic reader and operator-visible offset stream. They isolate Notifications persistence failures from Transfer Completion and the publisher.
- Earliest retained startup can create notifications for historical retained records. FinOps will not reconstruct events that the publisher never emitted or that Kafka no longer retains.
- Shared Kotlin mechanics reduce policy drift. The existing Transfer Completion suite guards against changing group behavior, retry timing, quarantine, and operator compatibility during extraction.
- PostgreSQL receipts, notifications, quarantine, and audit history will grow according to traffic and failure volume. Broker retention remains a separate environment choice.
