# Enable Kafka transfer event delivery

FinOps starts with delivery disabled by default. Transfers can still commit their outbox events while Kafka is absent. The default local Compose stack provides PostgreSQL. [Phase 4.2](phases/4.2.md) describes the Kafka and PostgreSQL Testcontainers verification.

## Provision

1. Apply Flyway through V12 as the migration owner. Create a dedicated non-owning PostgreSQL login for the consumer, with no inherited application or schema-owner grants. Run `psql -v runtime_role=your_consumer_role -f scripts/grant-transfer-completion-runtime.sql` as the migration owner. Use the same PostgreSQL database with a separate consumer connection pool. Keep the financial runtime grants on the financial login.
2. Use a broker administrator to create the event topic with the environment's fixed partition count, retention, replica count, and minimum in-sync replicas. Disable broker topic auto-creation. Coordinate retention with the longest consumer outage the environment expects to support. Keep the partition count fixed for the delivery contract.
3. Configure distinct Kafka publisher and consumer identities on an authenticated listener. Grant the publisher Topic Write on the configured topic and any permissions required by the broker for idempotent producing. Grant the consumer Topic Read and Group Read for the configured group, with no topic write access. Use deny-by-default authorization and keep topic creation and ACL administration separate from both application identities. Verify an unauthorized topic write fails before enabling delivery. [Kafka ACL reference](https://kafka.apache.org/41/security/authorization-and-acls/)

## Enable

Use an external Spring configuration file or an equivalent configuration source. Inject values through environment-managed secrets. The following example uses SASL over TLS with SCRAM. The broker supplies the corresponding authentication configuration.

```yaml
finops:
  kafka:
    enabled: true
    bootstrap-servers: ${FINOPS_BROKERS}
    topic: ${FINOPS_TRANSFER_TOPIC}
    group-id: ${FINOPS_COMPLETION_GROUP}
    security-protocol: SASL_SSL
    sasl-mechanism: SCRAM-SHA-256
    publisher:
      username: ${FINOPS_KAFKA_PUBLISHER_USER}
      password: ${FINOPS_KAFKA_PUBLISHER_PASSWORD}
    consumer:
      username: ${FINOPS_KAFKA_CONSUMER_USER}
      password: ${FINOPS_KAFKA_CONSUMER_PASSWORD}
    database:
      url: ${FINOPS_COMPLETION_DB_URL}
      username: ${FINOPS_COMPLETION_DB_USER}
      password: ${FINOPS_COMPLETION_DB_PASSWORD}
    timing:
      max-block-millis: 3000
      request-millis: 5000
      delivery-millis: 10000
      acknowledgment-margin-millis: 3000
      lease-millis: 30000
      poll-millis: 1000
      shutdown-millis: 5000
```

Set `SPRING_CONFIG_ADDITIONAL_LOCATION` to the external file. Use the JVM trust configuration appropriate to the broker certificate. Keep `acks=all` and idempotence enabled. The lease must exceed send blocking plus Kafka delivery and the acknowledgment margin, and it must fit Phase 4.1's 1-second to 5-minute bound. Ensure the application shutdown budget accommodates the configured worker stop behavior.

Verify a synthetic committed transfer yields one event and one projection. Run source-record checks through the migration-owner session or a separately authorized diagnostic session.

## Offset and failure behavior

A partition with no committed group offset starts at its earliest retained record. A valid committed offset resumes. A known out-of-range offset blocks that partition and preserves the committed position. Healthy partitions continue. A transient dependency failure holds the affected offset through backoff. A permanent record failure advances only after the quarantine decision commits. The consumer group can reassign partitions. Consumer receipts have no TTL and deduplicate retained records across group changes. Kafka retention is independent of PostgreSQL receipt retention. See [Phase 4.3 recovery](#phase-43-recovery) for controlled replay and quarantine.

Kafka authorizes the approved publisher to write to the topic. Schema and semantic validation establish the event's shape and identity. Neither Kafka ACLs nor event validation independently proves the underlying transfer committed. That guarantee depends on the transactional outbox and the trusted publisher. The consumer builds its projection only from validated events, under its own role, and does not read or modify authoritative financial tables.

## Phase 4.3 recovery

Before enabling recovery-aware workers, drain delivery, apply V10–V12, and run the [outbox recovery grants](../scripts/grant-outbox-recovery-runtime.sql) and current [consumer grants](../scripts/grant-transfer-completion-runtime.sql). Provide the restricted reader with broker metadata access needed to identify the cluster and topic. Apply [operator grants](../scripts/grant-event-recovery-operators.sql) with separate replay, release, and diagnosis group roles. Assign group membership to individual PostgreSQL login roles. Keep delivery disabled during a rollback until the recovery-aware deployment is restored. Preserve quarantine, audit, and outbox metadata.

The `finops.kafka.consumer-retry` and `finops.kafka.publication-retry` sections accept `first-millis`, `second-millis`, and `probe-millis`. Defaults are 1000, 2000, and 30000 for consumer retry and 30000, 60000, and 120000 for publisher retry. Both use a three-attempt burst and jitter. Publisher reclaim also waits for lease expiry. Correct shared publisher authentication or topic configuration before restarting paused workers.

Set `FINOPS_OPERATOR_DB_URL`, `FINOPS_OPERATOR_DB_USER`, and `FINOPS_OPERATOR_DB_PASSWORD` from the operator's approved connection and secrets. Run the packaged application in CLI mode. The invocations below use synthetic identifiers.

```sh
java -jar build/libs/finops.jar event-recovery replay 42 'verified decoder fix'
java -jar build/libs/finops.jar event-recovery release 3f348396-b4f3-4984-994a-5e1fc346b324 'corrected record size limit'
java -jar build/libs/finops.jar event-recovery inspect outbox
java -jar build/libs/finops.jar event-recovery inspect quarantine
java -jar build/libs/finops.jar event-recovery inspect replays
java -jar build/libs/finops.jar event-recovery inspect releases
java -jar build/libs/finops.jar event-recovery inspect offsets
```

Offset inspection uses `FINOPS_BROKERS`, `FINOPS_TRANSFER_TOPIC`, `FINOPS_COMPLETION_GROUP`, `FINOPS_DIAGNOSTIC_KAFKA_USER`, and `FINOPS_DIAGNOSTIC_KAFKA_PASSWORD`. Authentication defaults to SASL over TLS with SCRAM and can be set using `FINOPS_DIAGNOSTIC_SECURITY_PROTOCOL` and `FINOPS_DIAGNOSTIC_SASL_MECHANISM`. Give this identity only the metadata and group describe permissions needed for diagnostics. A known gap remains blocked. Any reset requires a separate authorized broker-admin procedure that records the previous position, retained range, chosen position, and reason.

Actuator's `finops.kafka.outbox.*` meters distinguish pending and parked events and show the oldest unpublished age in seconds. `finops.kafka.consumer.blocked.partitions` reports this instance's consumer assignment. Quarantine and replay metrics come from durable PostgreSQL state. Deployment tooling controls metrics exposure and dashboard and alert configuration. Routine diagnostic output excludes quarantine key and value bytes.

For deployments collecting Actuator through JMX, enable `SPRING_JMX_ENABLED=true` and set `MANAGEMENT_ENDPOINTS_JMX_EXPOSURE_INCLUDE=metrics` in the secured monitoring environment. The default HTTP API exposes only health and provides no recovery commands.
