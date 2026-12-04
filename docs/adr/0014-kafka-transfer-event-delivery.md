# ADR 0014 — Kafka transfer event delivery and consumer effects

The user approved the [Phase 4.2 design](../../openspec/changes/archive/2026-12-03-phase-4-2-kafka-integration/design.md) for implementation on 2026-12-03. [ADR 0003](0003-transaction-and-delivery-boundaries.md) and [ADR 0013](0013-transactional-outbox.md) retain the financial commit and lease boundaries.

## Publishing and ordering

An explicitly enabled Outbox publisher handles one in-flight event per application instance. It commits the claim, sends outside the database transaction with `acks=all` and producer idempotence, and then calls the bounded, token-fenced PostgreSQL acknowledgment. Failure or ambiguity leaves the event recoverable through expiry. A successful Kafka send can be repeated after a failure before acknowledgment. All copies preserve the outbox event ID.

The Kafka value is a strict UTF-8 JSON object containing the five `TransferCompleted` v1 fields. The key is the canonical transfer UUID. A fixed partition count keeps equal keys in the same partition. The consumer sees partition log order. Database commit order and account-wide order are outside the contract.

## Consumer commit boundary

The consumer owns a completion projection and receipt keyed by stable logical consumer and event ID. A separate restricted PostgreSQL role and connection pool isolate those writes. Receipt and projection commit together. Matching redeliveries succeed without new writes. Changed content under a known event ID or a second event ID for a known transfer fails processing.

Spring Kafka commits each successful record offset synchronously after the PostgreSQL transaction returns. Auto-commit and assignment-time commits are disabled. The listener stops on processing failure. On assignment, a missing offset starts at the earliest retained record, a valid offset resumes, and a known out-of-range offset stops delivery. Shutdown stops new work. Lease expiry and Kafka redelivery recover unfinished work.

## Trust and operational scope

The consumer builds its effect exclusively from the validated record. It has no read or write access to Transfer, Ledger, or Outbox. The publisher and consumer authenticate as separate Kafka identities, and broker ACLs authorize topic writes only for the approved publisher among runtime clients. Separate administrators provision the topic and security settings.

Schema validation and Kafka ACLs do not independently establish that a transfer committed. That property depends on the transactional outbox and the trusted publisher. Default local operation remains broker-free. [The runbook](../kafka-runbook.md) describes manual activation. Phase 4.3 covers additional delivery recovery.

[ADR 0015](0015-event-failure-recovery.md) supersedes listener-wide stopping for record failures with partition recovery and durable quarantine before offset advancement.

[ADR 0023](0023-notifications.md) adds an independent Notifications consumer that shares the Kotlin delivery mechanics and retains its own effect, quarantine, and replay authority.
