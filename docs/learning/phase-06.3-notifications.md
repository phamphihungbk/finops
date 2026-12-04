# Phase 6.3 learning — Notifications

Learner evidence pending.

## Walkthrough

- Trace the source bytes and Kafka group through the [shared listener](../../src/main/kotlin/com/finops/eventdelivery/TransferEventListener.kt), [strict codec](../../src/main/kotlin/com/finops/eventdelivery/TransferCompletedV1.kt), and [Notifications configuration](../../src/main/kotlin/com/finops/notification/internal/NotificationsConfiguration.kt).
- Find the commit boundary in the [notification store](../../src/main/kotlin/com/finops/notification/internal/NotificationStore.kt) and [V21 guards](../../src/main/resources/db/migration/V21__notifications.sql). Explain what an independent PostgreSQL session can see before and after the Kafka offset commit.
- Compare [partition recovery](../../src/main/kotlin/com/finops/eventdelivery/PartitionRecovery.kt) with the [operator CLI](../../src/main/kotlin/com/finops/eventoperator/RecoveryCli.kt). Identify which state belongs to a partition assignment and which state outlives restart.

## Exercises

1. Run `./gradlew test --tests '*NotificationEffectTest'`. Observe notification identity and recording time in PostgreSQL. Change the JSON representation within a test and predict the two outcomes for an exact logical duplicate and an identity conflict.
2. Run `./gradlew test --tests '*NotificationOffsetTest'`. Compare the pending offset and committed database state while the after-processing barrier is held. Trace the effect after reassignment.
3. Run `./gradlew test --tests '*NotificationReplayTest'`. Observe the audit records after an overlapping replay and after a disconnect. Explain what happens if the original replay committed but its response never arrived.
4. Use the [Kafka runbook](../kafka-runbook.md#phase-63-notifications) and an isolated broker to compare group positions with Notifications enabled, disabled, and restarted. Identify which PostgreSQL state makes a replay safe.

## Knowledge check

1. Where does a Kafka group ID matter, and where does the stable logical consumer identity matter?
2. Which PostgreSQL transaction guarantees one notification when a second event ID reuses the transfer?
3. Why does durable quarantine require both Kafka source identity and original bytes?
4. Which events can be recovered when a new Notifications group has no prior offsets?
5. How does session ownership prevent a disconnected operator from committing an old replay?
