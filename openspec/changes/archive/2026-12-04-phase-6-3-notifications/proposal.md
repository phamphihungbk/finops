# Phase 6.3 — Notifications

## Why

Phase 6.3 delivers the simulated notification effect described by FR-08. The transfer outbox and Kafka pipeline already publish a committed completion event and support crash recovery, giving Notifications a source that needs no financial database lookup. [Phase 6.3](../../../../docs/phases/6.3.md) · [Requirements](../../../../docs/requirements.md) · [Financial invariants](../../../../docs/financial-invariants.md)

## What Changes

- Consume the existing strict `TransferCompleted` v1 event in a separate Kafka group. Give Notifications its own logical consumer identity, restricted PostgreSQL role, and default-off activation. Persist one immutable internal notification with its receipt in the same commit, with no recipient.
- Preserve exact logical duplicates and the original recording timestamp. Quarantine permanent record failures, including both identity conflicts. Commit an offset only after the notification or matching quarantine is durable. Isolate blocked partitions and preserve group offsets across restarts and rollback.
- Extend the internal recovery CLI with separately authorized and audited single-entry Notifications replay, plus read-only Notifications diagnostics. Keep live offsets unchanged during replay and use consumer-specific Actuator metrics.
- Share the Kotlin delivery mechanics and v1 codec across both consumers. Keep effects, quarantine, and replay authority independent. Roll out Notifications while transfer writes and outbox publication continue.

## Capabilities

### New Capabilities

- `notifications` specifies the durable simulated notification, independent consumption, offset recovery, quarantine, replay, and operational boundary.

### Modified Capabilities

The existing [transfer event delivery](../../../specs/transfer-event-delivery/spec.md) and [transactional outbox](../../../specs/transactional-outbox/spec.md) requirements continue to govern the current publisher and Transfer Completion consumer. The Kotlin refactor must preserve their observed behavior.

## Impact

- Affects the modular monolith's Kafka listener infrastructure, a Notifications module and PostgreSQL migration and grants, operator CLI, and Kafka operational configuration. The trusted publisher, event contract, and financial transaction stay as specified in [ADR 0013](../../../../docs/adr/0013-transactional-outbox.md), [ADR 0014](../../../../docs/adr/0014-kafka-transfer-event-delivery.md), and [ADR 0015](../../../../docs/adr/0015-event-failure-recovery.md).
- Requires real Kafka and PostgreSQL acceptance tests with deterministic failures and the existing Transfer Completion regression suite. Record acceptance and learning independently. Obtain explicit human approval of the design before implementation and acceptance review before sync and archive. [Approval gates](../../../../AGENTS.md#openspec-approval-gates)

## Architecture documentation impact

- Update [system context](../../../../docs/architecture.md#system-context), [module ownership](../../../../docs/architecture.md#module-ownership-and-allowed-directions), and [PostgreSQL relationships](../../../../docs/architecture.md#postgresql-relationships) from the implemented listener, Modulith checks, migrations, and grants.
- Update the [publication and consumption diagram](../../../../docs/architecture-workflows.md#publish-and-consume) and [controlled replay diagram](../../../../docs/architecture-workflows.md#controlled-replay-and-release) from both consumer entry points and commit-boundary tests.
- Update the [Kafka runbook](../../../../docs/kafka-runbook.md), phase evidence, and implementation progress. Add a Notifications ADR and learning walkthrough. Verify affected sections and rendered diagrams against the final implementation before archive. [Architecture documentation review](../../../../docs/openspec-workflow.md#architecture-documentation-review)
