# Phase 4.3 — Event failure recovery

Learner evidence is pending.

## Walkthrough

- [Guarded claim and release](../../src/main/resources/db/migration/V10__outbox_recovery.sql) persist two independent deadlines. A committed claim consumes one attempt even if the worker dies before sending. Kafka confirmation and PostgreSQL acknowledgment still have a crash window.
- [Partition recovery](../../src/main/kotlin/com/finops/transfercompletion/internal/CompletionPartitionRecovery.kt) keeps retry state with the assignment. Seek preserves the failed position, pause avoids overtaking within the partition, and revocation invalidates the timer.
- [Quarantine](../../src/main/resources/db/migration/V11__consumer_quarantine.sql) makes a decision durable before a synchronous offset commit. Source identity and exact nullable bytes protect against false deduplication.
- [Replay admission and commit](../../src/main/resources/db/migration/V12__operator_recovery.sql) use one session guard and commit the successful audit outcome with the deduplicated effect. The session that loses its guard cannot continue through a different connection.

## Exercises

1. Run the outbox recovery integration tests. Compare the claim attempt count, lease expiry, and retry deadline after two claims. Change one deadline at a time and explain the selection result.
2. Trace the multi-partition failure test. Inspect both committed broker offsets while partition zero retries. Explain what happens if its assignment changes before its retry callback.
3. Force the quarantine insert to fail at commit. Observe the source position and receipt table from separate connections. Compare with a redelivery after quarantine commits.
4. Open two operator sessions against one unresolved entry. Inspect the active and rejected audit records, close the first connection, and reason about how a later request can recover.

## Knowledge check

1. Why count the committed claim instead of the observed send?
2. How do a lease deadline and retry deadline protect different behavior?
3. Which failures establish that the record is permanently invalid?
4. What causes a Kafka record to be redelivered after quarantine commits?
5. Why does quarantine identity include both the topic ID and exact original bytes?
6. How can healthy records progress while a partition waits for a retry?
7. Why must the replay effect and successful audit outcome commit together?
8. How does a lost operator connection affect replay ownership?
