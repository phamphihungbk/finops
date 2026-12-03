# Phase 4.2 — Kafka integration

**Learning status** — Pending learner evidence.

## Source walkthrough

- [Publisher](../../src/main/kotlin/com/finops/outbox/internal/KafkaOutboxPublisher.kt) sends between two PostgreSQL worker transactions. Producer idempotence handles producer retransmission. An outbox reclaim has a different lease token and may append the same event again.
- [Event codec](../../src/main/kotlin/com/finops/eventdelivery/TransferCompletedV1.kt) treats the transfer UUID as a routing key, the event UUID as logical identity, and the occurrence instant as typed data. An exact duplicate survives JSON formatting differences. An identity conflict fails processing.
- [Consumer store](../../src/main/kotlin/com/finops/transfercompletion/internal/TransferCompletionStore.kt) owns receipt and projection persistence under a separate JDBC transaction manager. Its database permissions establish an independent boundary even though both paths use one PostgreSQL database.
- [Listener configuration](../../src/main/kotlin/com/finops/transfercompletion/internal/TransferCompletionListener.kt) separates initial seek, transactional processing, and synchronous offset commit. A rebalance after database commit can cause redelivery before the offset advances.

## Exercises

Run the focused Kafka integration suites on a Docker host with the Gradle Java 21 toolchain.

| Exercise | Instructions | Investigate |
| --- | --- | --- |
| Observe duplicate publication | Run the [publisher fault test](../../src/test/kotlin/com/finops/transfercompletion/KafkaPublisherIntegrationTest.kt) and compare the two broker offsets and payloads. | Which identifiers change across reclaim? Why do both records route to the same partition? |
| Trace rebalance and replay | Pause at the committed-effect barrier in the [offset test](../../src/test/kotlin/com/finops/transfercompletion/KafkaOffsetsIntegrationTest.kt). Inspect the database and group offset from separate sessions. | What has committed before group ownership changes? |
| Break the consumer write | Run the [projection rollback test](../../src/test/kotlin/com/finops/transfercompletion/KafkaConsumerProcessingIntegrationTest.kt) and inspect both consumer tables after failure. | What would a separate receipt transaction leave behind? |
| Inspect broker permissions | Run the [broker ACL test](../../src/test/kotlin/com/finops/transfercompletion/KafkaActivationIntegrationTest.kt) and follow each client identity. | What does the broker verify? Which guarantee still depends on the outbox? |

## Interview questions

1. Why does producer idempotence leave the outbox reclaim window open?
2. Which ordering behavior does the transfer key preserve?
3. What differs between finding a receipt and verifying an exact logical duplicate?
4. Why does the consumer treat an existing transfer with another event ID as a failure?
5. What can happen after the database commits and before Kafka records the group offset?
6. Why distinguish a missing group offset from a known out-of-range offset?
7. How do Kafka ACLs and the consumer PostgreSQL role protect different boundaries?
8. What is observable when a publisher remains in flight after its lease expires?
