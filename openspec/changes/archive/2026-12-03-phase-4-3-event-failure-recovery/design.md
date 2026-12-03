# Phase 4.3 — Event failure recovery design

## Context

[Phase 4.2](../../../../docs/phases/4.2.md#acceptance-evidence-map) uses a single-record listener, synchronous offset commits, and a separate consumer data source. The listener currently stops on a processing failure or known offset gap. The publisher claims through PostgreSQL, sends outside the claim transaction, and acknowledges under a fresh token before expiry. [ADR 0003](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md), [ADR 0013](../../../../docs/adr/0013-transactional-outbox.md), and [ADR 0014](../../../../docs/adr/0014-kafka-transfer-event-delivery.md) establish the financial and delivery boundaries. The user approved this design for implementation on 2026-12-03.

## Goals / Non-Goals

Keep healthy partitions moving through a record-specific failure. Make an offset advance explainable by committed consumer processing or committed quarantine. Recover publication across worker loss without resetting its budget. Provide individually authorized recovery commands with durable audit evidence.

The scope excludes financial writes, new event schemas, retry topics, republishing quarantined consumer records, payload editing, batch replay, offset reset tools, dashboards, and alert routing. Ledger remains authoritative. Its postings, exact-money rules, and immutable financial history remain outside the recovery path.

## Decisions

### Partition scheduling and classification

Use the existing Spring Kafka consumer. Seek to the failed record and pause only its assigned partition while the consumer continues polling. Schedule resume without blocking the poll thread during backoff. Fence timer callbacks by assignment and discard them on revocation or shutdown. Keep one record per poll and preserve synchronous commit after success. A recovery error handler must not mark a retrying record recovered or let a subsequent offset from the same partition overtake it. Verify the behavior for two partitions assigned to the same listener. Retry topics allow an offset to advance while a record awaits later processing. The selected design retains source partition order through the retry path. [Spring Kafka partition controls](https://docs.spring.io/spring-kafka/docs/3.3.11/api/org/springframework/kafka/listener/AbstractMessageListenerContainer.html) · [Kafka consumer assignment and pause behavior](https://kafka.apache.org/39/javadoc/org/apache/kafka/clients/consumer/KafkaConsumer.html)

Classify malformed encoding or data, unsupported schema or type, key mismatch, and both explicit completion identity conflicts as permanent record failures. Roll back the consumer transaction before classifying a conflicting write as quarantinable. Match the named projection uniqueness conflict or a typed domain result. Generic integrity exceptions, authentication or configuration failures, and unknown exceptions cannot establish a permanent record failure. Retry recognized transient dependency failures in a fresh transaction. Keep unclassified, configuration, and known offset-gap failures blocked pending correction. Preserve Phase 4.2's earliest-retained behavior for truly missing offsets and no commit on assignment.

| Path | Default burst | Slow probes |
| --- | --- | --- |
| Consumer | Three total attempts, with delay targets of 1 and 2 seconds | 30 seconds |
| Publisher | Three total claims, with delay targets of 30 and 60 seconds | 2 minutes |

Use bounded jitter on every retry, including the first retry after reassignment or restart. Validate configurable timing and avoid tight loops. The consumer counter and timer are local to the current assignment. The next owner can start a fresh burst. Publisher deadlines persist per event. Broker-wide publisher cooldown is local to the instance so a known outage does not churn fresh eligible rows. Pause on shared authorization or topic configuration errors; the proposed first operational recovery is a corrected configuration and controlled restart. Committed attempts before classification still count.

### Quarantine handoff

Use a new migration to create quarantine in the consumer-owned schema. Uniqueness is scoped to the stable logical consumer and broker cluster ID, topic ID, partition, and offset. Resolve the cluster and topic IDs from trusted broker metadata and bind them to the subscription, with narrow metadata permissions. A missing or changed identity must not permit attribution to a guessed topic generation. Treat topic name as diagnostic metadata. Store original nullable key and value bytes exactly, distinguishing null from empty, along with safe diagnostic codes. Do not copy raw data or exception text into routine logs or metrics. [Kafka cluster metadata API](https://kafka.apache.org/39/javadoc/org/apache/kafka/clients/admin/Admin.html) · [Kafka topic identity API](https://kafka.apache.org/39/javadoc/org/apache/kafka/clients/admin/TopicDescription.html)

Check for an existing quarantine decision before reprocessing a redelivered record. If the bytes match, reuse the durable decision. On mismatch, preserve the original row and hold the partition. For a new permanent failure, commit quarantine in its own short Read Committed transaction after validation fails or consumer rollback completes. The listener can then return success for that position. If the write or its commit is uncertain, keep the offset blocked until redelivery verifies matching durable evidence. This intentionally handles the commit gap without a distributed transaction. A Kafka dead-letter topic would add broker-side provisioned storage and a second publication boundary.

### Publisher retry and parking

Extend delivery metadata through a forward-only migration. In the existing guarded claim, sample database time and persist the attempt increment, lease token, expiry, and jittered retry deadline atomically. Reserve the retry deadline before broker I/O so a crash cannot reset it. Reclaim observes the later of lease expiry and the persisted deadline, while parked and published rows stay ineligible. Preserve oldest-first preference among eligible unlocked rows. Keep the existing batch and lease bounds and one outstanding claim per application publisher. Use a short Read Committed claim, then send, then a short guarded acknowledgment or parking transaction. Kafka stays outside the database transactions.

Park only on a confirmed event-specific permanent failure. Lock the event and check current token and strict expiry at database time before writing the reason. Keep the row unpublished. An outage, timeout, or uncertain acknowledgment remains eligible for slow probes with the same immutable identity after both deadlines. Use guarded release against one parked unpublished row. Release and its audit commit together, preserving the previous count and reason and resetting the next burst's attempt count. Honor existing deadlines and let the normal publisher obtain a new token. Ensure the old SQL entry points cannot bypass the new eligibility rules.

### Controlled replay and permissions

Use an internal CLI with individually authenticated attribution and separate replay, release, and diagnostic permissions. Derive the actor from the trusted authentication context for audit. Limit raw payload reads to an authorized replay path or explicitly privileged diagnostics. Keep the financial and publisher identities separate from replay database execution. A release role cannot replay and a replay role cannot release or write to the source topic. No role for this CLI needs group offset alteration privileges. Use guarded persistence operations and environment-managed credentials. Keep replay code in the consumer boundary so it can reuse normal validation and the receipt/projection work.

Use an assigned replay attempt ID, a durable admission record, and one nonblocking PostgreSQL ownership guard per quarantine entry. The proposed guard is a session advisory lock on a dedicated connection held from accepted admission through the effect and outcome commit. Use that same physical connection for the effect, so losing the guard connection cannot leave an older attempt independently able to commit. Enforce bounded transaction and session timeouts, always close the connection on exit, and keep rejection audit inserts independent of the locked entry. Recheck unresolved state under ownership. Audit `REPLAY_IN_PROGRESS` without waiting for the active attempt's processing. Audit an already resolved request and return `ALREADY_RESOLVED`.

Persist an accepted start before processing. In one Read Committed transaction, recheck ownership and apply the existing receipt and projection logic, then record the success or duplicate outcome and resolve the entry. Roll back a failed effect before recording the failed attempt. Make terminal audit recording share the success commit so a lost response cannot turn a committed success into an interruption. If a worker disappears, a recovery pass or later request can acquire ownership independently and mark the abandoned start interrupted. Never launch processing from interruption recovery alone. Acquire the quarantine guard before consumer receipt/projection locks and avoid locking multiple quarantine entries per request. A timed lease alone would allow an old connection to write after a new owner takes over unless the effect transaction also fences ownership.

### Diagnostics and evidence

Use Actuator for bounded-cardinality backlog and outcome measures. Keep source coordinates, retry deadlines, and actor-specific detail in authorized CLI diagnostics. Use database-owned values for durable counts and document instance-local scope for assignment metrics. The CLI diagnoses offsets without resetting them. Broker administration owns any audited reset procedure.

Use deterministic test seams, real Kafka and PostgreSQL, and independent observations of the consumer rows, outbox metadata, broker offsets, and audit records. Verify healthy-partition progress, assignment changes, both commit gaps, overlap rejection, interrupted replay, lease expiry, and no new financial effects. Include single-broker limits and capture evidence for every changed scenario. Propose a new recovery ADR linked from ADR 0013 and ADR 0014 after approval.

## Risks / Trade-offs

- A quarantined record can be replayed after later records in its original partition have succeeded. The replay effect remains deduplicated and the audit shows when it ran.
- Backoff does not prevent retention gaps during a prolonged outage. Hold the affected partition and require broker-admin intervention when the committed offset is no longer available.
- Quarantine evidence and audits grow without automatic expiry. Track backlog and storage and restrict payload access.
- A broker acknowledgment can precede a crashed database update. Reuse the same event across new claims and let the consumer receipt protect its effect.
- A shared PostgreSQL outage can prevent quarantine or audit writes. Leave offsets blocked and avoid reporting an unaudited operation as successful.

## Migration Plan

Drain and disable delivery workers and operator recovery commands before changing claim SQL and grants. Apply forward-only migrations and grants as the migration owner. Preserve existing published state, event identity, receipts, and projections. Initialize historical retry fields with no invented attempts. Verify no remaining grant or worker path bypasses retry eligibility, then enable the recovery-aware build with explicitly provisioned broker metadata access and operator identities. Financial append remains on its existing contract. If rollout stalls, keep delivery disabled and retain recovery state until a compatible deployment is restored.
