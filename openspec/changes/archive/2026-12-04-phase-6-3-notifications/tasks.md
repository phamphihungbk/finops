# Phase 6.3 tasks

Implementation starts after explicit human approval of the [design](design.md). Scenario IDs refer to the [Notifications delta](specs/notifications/spec.md).

## 1. Independent consumer and activation

- [x] 1.1 Add Notifications configuration, a distinct group and Kafka principal, and a separate restricted PostgreSQL login and pool. Wire a default-off listener to the provisioned topic and reject collisions with the configured Transfer Completion group. Verify fan-out, ACL enforcement on a real broker, broker-free startup, and required settings and topic behavior (NT-01, NT-02, NT-05, NT-06). Update the system context, module ownership, and Kafka configuration documentation.
- [x] 1.2 Extract the existing Kotlin delivery mechanics and reuse the strict v1 codec. Verify strict schema and canonical key handling, bounded shutdown, and preserved Transfer Completion behavior (NT-04, NT-23). Update the publication and consumption diagram and verify shared versus consumer-owned dependencies with Spring Modulith.
- [x] 1.3 Exercise the forward migration and independent Notifications lifecycle while transfers, publication, and Transfer Completion continue. Verify existing Notifications offsets and PostgreSQL state survive disabling and reenabling (NT-07, NT-08). Record the rollout and rollback procedure in the Kafka runbook.

## 2. Guarded, immutable notification effect

- [x] 2.1 Add Notifications-owned receipt and effect tables and guarded PostgreSQL operations. Verify the four-field notification row, atomic commit, exact logical duplicates including equivalent encodings, original recording time, and both identity conflicts (NT-09 through NT-12). Update the PostgreSQL relationships diagram from the final constraints.
- [x] 2.2 Verify actual PostgreSQL role grants with independent runtime and operator logins. Demonstrate denial of direct writes, financial and Transfer Completion data access, and cross-consumer operations while approved calls remain usable (NT-03). Record the final privileges and provisioning procedure.
- [x] 2.3 Use synchronized PostgreSQL attempts to verify equivalent and conflicting writes against the same notification identity. Check one committed effect and receipt, including rollback of the losing conflicting receipt (NT-13, NT-14).

## 3. Offsets and durable quarantine

- [x] 3.1 Verify missing and valid group offsets, known gaps, retry burst and slow probes, ownership changes, unclassified or permission failures, and unaffected partitions and Transfer Completion (NT-15 through NT-17, NT-20 through NT-22). Confirm the configured defaults and diagnostics in the runbook.
- [x] 3.2 Use deterministic fault points around database commits and offset acknowledgment to verify rollback and post-commit redelivery. Observe database rows from an independent session and inspect group offsets on the broker (NT-18, NT-19). Update the consumer diagram with the verified acknowledgment boundary.
- [x] 3.3 Add Notifications-owned quarantine under guarded operations. Verify both identity conflicts and invalid records, failure or uncertainty during quarantine persistence, original-byte matching and mismatch, and independent quarantine of the same source record by both consumers (NT-04, NT-24 through NT-28). Document source identity, recovery behavior, and raw record access.

## 4. Controlled replay and diagnostics

- [x] 4.1 Add Notifications to the existing internal CLI with separately authorized single-entry replay. Verify original-only input, authenticated operator attribution, atomic effect and resolution, duplicate replay, continuing failure, and unchanged live offsets (NT-29 through NT-31, NT-35). Update the controlled replay diagram.
- [x] 4.2 Gate replay ownership and exercise overlapping operators, disconnect before commit, and response loss after commit. Verify immediate audited rejection, safe interruption and a fresh authorized request, and preservation of a committed audit and result (NT-32 through NT-34).
- [x] 4.3 Expose consumer-specific Actuator metrics and read-only CLI diagnostics. Verify offset-gap diagnosis leaves both groups unchanged, raw records stay restricted, and PostgreSQL retention survives source expiration and restarts (NT-36 through NT-38).

## 5. Integrated verification and review

- [x] 5.1 Run focused tests and a clean Gradle build using real Kafka and PostgreSQL with deterministic test-only fault points. Rerun the complete existing Transfer Completion suite. Record evidence for every NT scenario and run strict OpenSpec validation.
- [x] 5.2 Record the Notifications ADR, update the phase runbook and implementation progress, and add a walkthrough, exercises, and unanswered knowledge check. Keep learner evidence pending. Compare the affected architecture sections and diagrams with the final code, settings, migrations, grants, and tests. Render the changed Mermaid diagrams, validate local links and anchors, and present evidence and limitations for review.


## Implementation review

| Check | Evidence |
| --- | --- |
| Acceptance | [38 scenarios](../../../../docs/phases/6.3.md#acceptance-evidence) mapped to 32 Notifications tests using Kafka 3.9.1 and PostgreSQL 17.12 Testcontainers. |
| Focused Gradle | Notifications, the existing Transfer Completion suite (30 tests), and Modulith passed 68 tests with zero failures, errors, or skips. Detekt passed. |
| Clean Gradle | `./gradlew clean build --continue` passed 393 tests with zero failures, errors, or skips. Flyway V21, jOOQ generation, ktlint, Detekt, Modulith and JAR assembly passed. An earlier clean run exposed a test-broker ACL propagation race. The fixture now checks topic access using the actual principals before starting either consumer. |
| Architecture | Headless Chrome rendered all 15 Mermaid diagrams. Verified local links and compared the [module and relationships views](../../../../docs/architecture.md) and [delivery and replay diagrams](../../../../docs/architecture-workflows.md#publish-and-consume) with the shared listener, migration, grants, CLI, and test evidence. |
| OpenSpec | Explicit strict validation of this change and strict project validation passed. |

### Review findings

- **Low · accepted limitation.** First activation can process only retained records. FinOps cannot create notifications for records that were never emitted or have expired from the topic. [Offset and rollout procedure](../../../../docs/kafka-runbook.md#phase-63-notifications)
- **Low · verification limit.** Rollout and role grants were verified with isolated containers. The shared-environment cutover remains an operations step. [ADR 0023](../../../../docs/adr/0023-notifications.md)
- **Low · historical link.** The archived Phase 4.3 review points to the former source path for partition recovery. The [current walkthrough](../../../../docs/learning/phase-04.3-event-failure-recovery.md) links to the shared implementation.
- Reviewed Kotlin module boundaries, acknowledgment, financial authority, unique identities, concurrent PostgreSQL outcomes, quarantine, replay fencing and permissions, and deterministic failure tests. The recorded verification found no unresolved defects.

## Workflow follow-up

Obtain explicit human acceptance review before syncing the canonical spec or archiving the change.

## Archive review

- Human archive approval received on 2026-12-04. All 14 implementation tasks and all four planning artifacts were complete.
- The [acceptance evidence](../../../../docs/phases/6.3.md#acceptance-evidence) maps NT-01 through NT-38 to 32 Notifications integration tests. The fresh pre-archive run passed 68 tests, including all 30 Transfer Completion regressions and six Modulith checks, with zero failures, errors, or skips. It used authenticated Kafka 3.9.1 and PostgreSQL 17.12 Testcontainers. Detekt passed. The implementation clean build passed 393 tests.
- Compared [system context, modules, and database relationships](../../../../docs/architecture.md), the [delivery and replay diagrams](../../../../docs/architecture-workflows.md#publish-and-consume), and the [Kafka runbook](../../../../docs/kafka-runbook.md#phase-63-notifications) with the [shared listener](../../../../src/main/kotlin/com/finops/eventdelivery/TransferEventListener.kt), [consumer activation](../../../../src/main/kotlin/com/finops/notification/internal/NotificationsConfiguration.kt), [V21 guards](../../../../src/main/resources/db/migration/V21__notifications.sql), [role grants](../../../../scripts/grant-notifications.sql), and integration tests. All 15 diagrams rendered, and links and anchors in the changed documents resolved.
- The [canonical Notifications specification](../../../specs/notifications/spec.md) preserves all eight requirements and 38 scenarios. [ADR 0023](../../../../docs/adr/0023-notifications.md) records the approved boundaries. The reviewed implementation and isolated rollout tests cover the preceding clean and focused runs. Learner evidence is pending.
