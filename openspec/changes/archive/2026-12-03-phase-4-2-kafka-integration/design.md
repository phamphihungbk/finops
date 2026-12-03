# Phase 4.2 design

**Status** — Implementation approved on 2026-12-03. Archive approval is pending.

## Context

The [outbox worker](../../../../src/main/kotlin/com/finops/outbox/internal/OutboxWorker.kt) owns separate Read Committed claim and acknowledgment commits. [ADR 0013](../../../../docs/adr/0013-transactional-outbox.md) fixes the event fields, batch and lease bounds, and strict acknowledgment deadline. [ADR 0003](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md) keeps external I/O outside financial writes and consumer deduplication in the same commit as the durable effect. The [delivery delta](specs/transfer-event-delivery/spec.md) extends these boundaries to Kafka.

## Goals / Non-Goals

**Goals**

- Deliver the committed outbox event with a fenced database acknowledgment after confirmed Kafka success.
- Define strict v1 wire compatibility, partition ordering, and a durable consumer effect independent of authoritative financial tables.
- Verify authentication, authorization, rebalances, rollback, and redelivery on real Kafka and PostgreSQL.

**Non-goals**

Distributed transactions, global or account-wide delivery order, new financial event types, ledger or transfer changes, notifications, consumer receipt cleanup, and a Kafka service in default Compose. Partition-level recovery, backoff, dead letters, and controlled replay belong to [Phase 4.3](../../../../docs/phases/4.3.md). Notifications remain [Phase 6.3](../../../../docs/phases/6.3.md).

## Decisions

### Activated delivery and topic provisioning

Use one default-off delivery flag to gate the publisher, listener, Kafka clients, and consumer-specific data source. The disabled path starts without Kafka or consumer credentials and leaves Phase 4.1 recording active. When enabled, validate explicit brokers, topic, consumer group, publisher and consumer credentials, consumer database credentials, and producer timing before workers start.

Provision one transfer-events topic outside the runtime with broker auto-creation disabled and consumer auto-creation disabled. Keep its partition count fixed in this phase. Each environment chooses partition count and Kafka retention. Use at least two partitions in integration tests. Default local Compose stays broker-free. Use Kafka and PostgreSQL Testcontainers for reproducible verification and document a runbook for enabling the application against an explicitly provisioned broker.

### Publisher and failure boundary

Place the Kafka publisher behind Outbox's internal worker boundary. Each app instance runs one non-overlapping publish loop and claims one event at a time. Multiple app instances obtain disjoint live claims with the existing PostgreSQL worker.

1. Commit the claim and obtain the event, token, and expiry.
2. Encode and send outside any database transaction. Require idempotent producing and `acks=all` and wait for a successful broker result. Kafka can retry within the configured delivery timeout. The application does not send the event again under the same lease after a failed or uncertain send.
3. On success, call the existing PostgreSQL acknowledgment operation in a separate transaction. `NOT_CURRENT_CLAIM` leaves the row as PostgreSQL found it. If the broker may have accepted the record but PostgreSQL does not record acknowledgment, a later claim can send the same event again.

Reject configurations that disable idempotence, weaken `acks=all`, or supply an invalid outbox lease. Keep timeout values configurable. Require the lease to exceed the sum of producer `max.block.ms`, `delivery.timeout.ms`, and the documented margin for claim completion and acknowledgment. Preserve the client constraints for valid idempotent producer settings. Budget checks prevent known mismatches. PostgreSQL still samples time under the event lock and fences a late worker. Producer idempotence handles producer-level retries. It does not deduplicate separate outbox claims. [Kafka producer configuration](https://kafka.apache.org/41/configuration/producer-configs/)

A broker transaction cannot include the PostgreSQL acknowledgment or consumer write. The design accepts at-least-once delivery with a deduplicated database effect and retains bounded Phase 4.1 expiry recovery.

### Wire contract and ordering

Use explicit UTF-8 JSON with exactly the five v1 fields. Emit UUID strings, integer version `1`, and a UTC ISO 8601 timestamp preserving the outbox instant at PostgreSQL precision. The Kafka key is the canonical `transferId` UUID string. Keep key and payload codec explicit so Kafka headers or Java type names do not choose a schema.

Validate UTF-8, the complete JSON object, duplicate keys, exact field set, scalar types, UUIDs, timestamp, event type and version, and agreement between Kafka key and payload before database processing. Compare typed values. Equivalent timestamp representations resolve to the same instant, and the parser rejects values that cannot be persisted exactly. A new schema version needs an explicit contract.

A fixed partition count keeps duplicate publications with the same transfer ID routed to the same partition. The consumer follows partition log order. Claim order, financial commit order, and account-wide order are outside that contract. One logical v1 event per transfer requires no sequence number or reorder buffer. An event ID key would also group repeats of one event, while a transfer ID key preserves transfer identity if the stream later gains another event type. This phase continues to publish only transfer completions.

### Consumer persistence and isolation

Put the listener and processing service in a consumer-owned module and keep access to the Kafka v1 contract narrow. Share the wire contract through an explicit module boundary. Keep Outbox persistence, the claim token, and worker internals private. The consumer builds its projection exclusively from the validated record. It uses no source-table queries or foreign keys to Transfer, Ledger, or Outbox. Exact monetary values and authoritative postings and balances stay with the financial path. The projection neither posts money nor represents notification delivery.

Use a separate consumer data source and an explicitly qualified PostgreSQL transaction manager. Keep the existing financial data source and transaction manager as the financial defaults. The separate non-owning consumer role gets schema access needed for its two tables and SELECT and INSERT on those tables. It receives no privileges on authoritative tables and no UPDATE, DELETE, or TRUNCATE on its own tables. Migration ownership stays separate.

The consumer uses one Read Committed transaction for a receipt unique on `(consumer_name, event_id)` and the transfer-completion projection keyed by transfer ID with the originating event ID and occurrence instant. Use a stable logical consumer name independent of the Kafka group. Insert the receipt first. If it already exists, read the committed projection by event ID and compare the logical event. A matching record succeeds without further writes. A changed value is a processing failure. A new receipt with a transfer ID already projected fails the uniqueness constraint and rolls back that receipt. Retain the receipt and projection without a TTL. A single projection could double as a receipt but would make the deduplication-and-effect transaction boundary less explicit.

### Offsets, rebalance, and shutdown

Use a Spring Kafka record listener calling the separate transactional processing service. Disable auto-commit and assignment-time commits. Use container-managed synchronous `RECORD` acknowledgment after successful service return. Ensure the container does not treat an error handler as a recovered success. Stop the listener on validation, conflict, or database processing failure and preserve the failed offset. A stopped container can lose assignments, and another instance may encounter the same failure. Partition-level recovery belongs to Phase 4.3. [Spring Kafka listener behavior](https://docs.spring.io/spring-kafka/reference/kafka/receiving-messages/message-listener-container.html)

On assignment, explicitly seek to the beginning for a partition with no committed group offset. Resume a valid committed offset. An offset equal to the current log end is a valid position. Stop on a known out-of-range committed offset and disable automatic fallback. Seeking on assignment commits no offset. If Kafka has already expired the offset metadata, the broker reports it as missing. Existing receipts still deduplicate retained records. A retained topic cannot supply records already removed by retention. [Kafka consumer settings](https://kafka.apache.org/41/configuration/consumer-configs/)

Stop taking new work at shutdown. Bound the wait for the in-flight send or consumer record. Acknowledge only within the existing success rules. Leave uncertain sends recoverable by lease expiry and uncommitted offsets recoverable through redelivery. A committed database effect remains safe if shutdown or rebalance interrupts the offset commit.

### Topic trust boundary

Use separate authenticated broker identities for publishing and consuming, with deny-by-default authorization. Grant the publisher only the permissions needed to publish idempotently to the configured topic. Grant the consumer topic read and configured group access without topic write. A separate administrative identity provisions topics and ACLs. The enabled runbook describes credential and transport configuration with environment-managed secrets. Use separate synthetic identities in tests and verify broker-enforced denials. [Kafka authentication](https://kafka.apache.org/41/security/authentication-using-sasl/) · [Kafka authorization](https://kafka.apache.org/41/security/authorization-and-acls/)

Schema and semantic validation prove that an event conforms to its contract. Kafka access control establishes which identity may write to the topic. Neither independently proves that the underlying financial transaction committed. That guarantee depends on the correctness of the transactional outbox and the trusted publisher.

## Risks / Trade-offs

- A send can succeed yet be delivered again after lease expiry. Require the same stable event ID and idempotent consumer effects.
- A stopped listener can reduce availability for other assigned partitions. Preserve the failed position and leave finer recovery for Phase 4.3.
- Receipt and projection storage grows with processed events. Topic retention and consumer receipt retention serve distinct purposes.
- Broker acknowledgment durability depends on the environment's replica and in-sync replica settings. A disposable single-broker fixture demonstrates client behavior and access control rather than multi-broker resilience.

## Migration and verification

Add only the consumer-owned schema and grants in a new migration. Confirm the application starts disabled without Kafka. Provision the topic and authenticated identities before enabling delivery. Keep financial routes and their rollout gates independent.

Use real Kafka and PostgreSQL Testcontainers with deterministic test-only barriers and failure points. Exercise failure after Kafka acceptance before outbox acknowledgment, after receipt insert before projection commit, and after PostgreSQL commit before a rebalance interrupts offset commit. Verify permissions, strict encoding, concurrent publication order, offset initialization, bounded shutdown, and retry under lease expiry. Report measured results and limits. Write a new delivery ADR linked from ADR 0003 and ADR 0013 after approval, update the affected architecture views and phase evidence, and keep learner evidence independent.
