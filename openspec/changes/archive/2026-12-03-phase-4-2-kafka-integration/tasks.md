# Phase 4.2 tasks

Implementation starts after explicit human approval of the [design](design.md). The [delta](specs/transfer-event-delivery/spec.md) defines acceptance.

## 1. Activation, infrastructure, and trust boundary

- [x] 1.1 Resolve and pin compatible Spring Kafka and Kafka Testcontainers dependencies with official documentation. Add real PostgreSQL and authenticated Kafka fixtures, provision a fixed topic with at least two partitions, and verify an application context starts without Kafka or consumer credentials when disabled.
- [x] 1.2 Wire the single activation flag and validate enabled broker, topic, group, credentials, and producer timing. Verify rejection of incomplete settings, weakened acknowledgments, disabled idempotence, or a lease that cannot cover the send budget. Verify an unavailable or missing topic is neither auto-created nor treated as an acknowledged delivery.
- [x] 1.3 Configure separate publisher and consumer identities on the real test broker. Verify that the approved publisher writes and the consumer reads under its configured group, while consumer and unauthenticated writes are denied. Add the enabled-run runbook with explicit topic provisioning, required permissions, retention, replica settings, credentials, offset start policy, and the topic trust limitation. Keep default Compose broker-free.

## 2. Wire contract and outbox publisher

- [x] 2.1 Implement the strict five-field v1 codec. Verify raw Kafka record bytes, canonical transfer UUID keys, UTC occurrence times, and validation before opening a database transaction. Cover malformed encoding or JSON, missing and extra fields, duplicate keys, invalid field values, unsupported types and versions, and missing or mismatched keys.
- [x] 2.2 Implement one-event publisher cycles outside database transactions. On real PostgreSQL and Kafka, verify the claim commits before sending, Kafka confirmation precedes a separate guarded acknowledgment, and an expired or stale token cannot complete the row. Inject broker failure and the gap between successful send and outbox acknowledgment. Verify expiry recovery republishes the same event ID.
- [x] 2.3 Verify fixed-partition routing and ordering with controlled concurrent publishers. Demonstrate same-key duplicates retain their partition and that two distinct transfers can arrive in a different order than their claims, while consumption follows partition log order.

## 3. Consumer persistence, offsets, and lifecycle

- [x] 3.1 Add the consumer-owned receipt and projection migration and restricted role grants. Configure the dedicated consumer data source and transaction manager. Verify that the role can read and insert its two tables, cannot modify existing rows, and cannot access Transfer, Ledger, or Outbox data.
- [x] 3.2 Implement transactional receipt and projection persistence from validated event values alone. Verify one effect for exact logical duplicates and independent rollback for both identity conflicts. Inject a failure after receipt insert and prove neither row commits. Verify the logical consumer name stays stable across Kafka group changes and receipt and projection rows are retained.
- [x] 3.3 Configure synchronous per-record offset commits after successful database return. Disable auto-commit and assignment-time commits. Verify malformed records, identity conflicts, and write failures stop the listener without advancing the failed offset, and exact duplicates can advance it after successful processing.
- [x] 3.4 Verify offset assignment with real Kafka for a missing offset, a valid committed offset including log end, and a known out-of-range offset. Use deterministic barriers to induce a rebalance after PostgreSQL commits but before the offset commits. Verify the next consumer redelivers, records one effect, and advances the offset.
- [x] 3.5 Implement bounded publisher and consumer shutdown. Verify new work stops while work in flight is bounded, and verify unfinished send and consumer work remain recoverable by lease expiry or redelivery.

## 4. Architecture and acceptance evidence

- [x] 4.1 Record the delivery decisions in a new ADR linked from ADR 0003 and ADR 0013. Update only the affected architecture sections and system, module dependency, database relationship, and outbox workflow diagrams. Verify against final wiring, migration, grants, and tests, then render the changed diagrams and resolve local links.
- [x] 4.2 Run focused Kafka and PostgreSQL integration tests, the complete Gradle build, and strict OpenSpec validation. Map observed results and limitations to every acceptance scenario in the phase and progress records. Add a learning walkthrough, exercises, and unanswered knowledge check on publishing, ordering, ACLs, offsets, rebalance, and database deduplication. Keep learner evidence pending until supplied.

## Archive review

The user approved archiving Phase 4.2 on 2026-12-03. All 13 implementation tasks were complete. The pre-archive `./gradlew --no-daemon clean build` passed 165 tests with zero failures, errors, or skips. The 18 Kafka integration tests ran on Kafka 3.9.1 and PostgreSQL 17.12 and covered the 19 scenarios in the [acceptance evidence map](../../../../docs/phases/4.2.md#acceptance-evidence-map).

The [system context, module boundaries, and database relationships](../../../../docs/architecture.md) match the default-off [delivery wiring](../../../../src/main/kotlin/com/finops/eventdelivery/KafkaDeliveryProperties.kt), [module tests](../../../../src/test/kotlin/com/finops/ArchitectureTest.kt), [V9](../../../../src/main/resources/db/migration/V9__transfer_completion_consumer.sql), and [consumer grants](../../../../scripts/grant-transfer-completion-runtime.sql). The [publish and consume workflow](../../../../docs/architecture-workflows.md#publish-and-consume) matches the [publisher](../../../../src/main/kotlin/com/finops/outbox/internal/KafkaOutboxPublisher.kt), [listener](../../../../src/main/kotlin/com/finops/transfercompletion/internal/TransferCompletionListener.kt), and [rebalance tests](../../../../src/test/kotlin/com/finops/transfercompletion/KafkaOffsetsIntegrationTest.kt). All eight Mermaid diagrams rendered, and local links resolved. The single-broker fixture covers authentication and authorization. Production TLS, replication, and failover are outside its scope.

The [canonical spec](../../../specs/transfer-event-delivery/spec.md) contains the seven requirements and all 19 scenarios from the reviewed delta. Learner evidence remains pending.
