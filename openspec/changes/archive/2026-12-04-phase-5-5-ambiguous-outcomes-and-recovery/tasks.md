# Phase 5.5 tasks

Implementation followed explicit human approval of the [design](design.md). Scenario IDs refer to the [payment recovery delta](specs/payment-recovery/spec.md).

## 1. Durable work and dispatch window

- [x] 1.1 Add a forward Flyway migration for unique outcome and reversal work, dispatch windows, and guarded producer writes. Verify producer rollback, creation without an ambiguity observation, exact duplicate producers, and idempotent seeding from representative V16 data. Compare Payment evidence, versions, holds, and sealed history across the upgrade (PR-01 through PR-04). Update the PostgreSQL relationships diagram from the final constraints.
- [x] 1.2 Open the window with submission start and close it with the original invocation fence on exit. Verify an open window excludes work, a confirmed close makes it eligible, stale closure cannot change ownership, and an abandoned invocation becomes eligible only after database expiry (PR-05 through PR-07). Update the existing submission workflow with the window and crash path.

## 2. Guarded claims and durable retry

- [x] 2.1 Implement short PostgreSQL claims, deterministic eligibility ordering, skip-locked selection, one active claim per instance, and strict expiry and token checks. Use barriers and independent PostgreSQL sessions to prove worker competition, tie breaking, stale or exactly expired tokens, unknown claim commit, and abandoned claim handover (PR-08 through PR-11).
- [x] 2.2 Persist attempt charging and next eligibility at claim, with the agreed defaults and configurable jitter, backoff, and lease. Verify known and unknown outcomes, interrupted scheduling, inherited progress, and exhaustion after both a reported failure and an abandoned last claim. Verify durable result recognition before reporting exhausted work as unresolved (PR-23 through PR-26).
- [x] 2.3 Implement guarded permissions for producers, recovery, and restricted diagnostics. Test denied direct mutation, expired or replaced tokens across all recovery write paths, and sanitization of diagnostic output (PR-10, PR-30).

## 3. Pinned status and separate evidence

- [x] 3.1 Implement read-only outcome routing that prefers committed evidence and uses the existing pinned status adapter only when needed. Use a separate authenticated simulator JVM over HTTP to verify both timeout windows, terminal success and rejection, pending, `NOT_EXECUTED`, stale consistent status, transport failure, and no submit or repin request (PR-12 through PR-15, PR-23).
- [x] 3.2 Record verified status evidence in a separate fenced transaction under the current locked Payment version. Use a real HTTP barrier and independent PostgreSQL session to prove the network wait holds no transaction or financial lock. Test reordered results, pin mismatch, contradictory evidence, and a delayed response after lease expiry (PR-10, PR-13, PR-16, PR-27, PR-28).

## 4. Fenced local apply and handoff

- [x] 4.1 Reuse guarded Phase 5.4 outcome and reversal application inside the same transaction as work completion. Verify no provider I/O for stored reversal evidence, exact settlement and inverse postings, rejection release, and duplicate-first recognition of an authorized explicit apply. Reconstruct booked and available funds independently (PR-12, PR-17, PR-18, PR-22).
- [x] 4.2 Exercise the atomic apply boundary against real PostgreSQL. Inject rollback after provisional evidence-independent financial writes or completion, expire the lease during apply, and inject a lost commit response. Verify that evidence survives and that no stale claim commits or posts twice (PR-19 through PR-21).
- [x] 4.3 Implement the durable reconciliation handoff and read-only diagnostics. Prove a pin mismatch, evidence conflict, and exhaustion retain existing funds and metadata, survive restart, and never enter automatic requeue. Update the recovery workflow and architecture ownership notes from the verified apply and handoff transitions (PR-25, PR-27 through PR-30).

## 5. Cutover and review

- [x] 5.1 Implement and verify the default-off worker, capability-aware claim selection, and independent provider and apply gates. Verify an isolated V16 upgrade and document the pause, drain, migration, seed, writer upgrade, and separate activation sequence, with rollback preserving durable progress. Record the approved decisions in a new ADR and link the relevant ADRs (PR-04, PR-31 through PR-34).
- [x] 5.2 Run focused and full Gradle verification with PostgreSQL, a separate simulator HTTP process, related regressions, and Modulith. Run strict OpenSpec validation. Map every acceptance scenario to observed evidence. Verify changed architecture prose, diagrams, and links against the final code, permissions, migration, and tests, then render affected Mermaid blocks.
- [x] 5.3 Update phase progress and write the learning walkthrough, exercises, and unanswered knowledge check. Record review findings with severity and source references. Keep learner evidence pending.

## Implementation review

| Check | Evidence |
| --- | --- |
| Acceptance | [34 scenarios](../../../../docs/phases/5.5.md#acceptance-evidence) verified on PostgreSQL 17.12 and over HTTP with a separate simulator JVM for provider cases. |
| Focused Gradle | `./gradlew test --tests 'com.finops.payment.PaymentRecovery*Test' --tests '*ArchitectureTest' detekt` passed 26 tests. |
| Full Gradle | `./gradlew clean build` passed 299 tests. Both runs reported zero failures, errors, and skips. The full build regenerated jOOQ against V17 and ran ktlint, Detekt, and Modulith checks. |
| OpenSpec | `openspec validate --all --strict` passed for the active change and 10 canonical specs. |
| Documentation | Headless Chrome rendered all 13 Mermaid diagrams. Local links and 34 evidence rows resolved. Reviewed [architecture](../../../../docs/architecture.md), [workflows](../../../../docs/architecture-workflows.md#payment-outcome-recovery), and the [runbook](../../../../docs/phases/5.5.md#activation-and-rollback) against V17, the worker, grants, and failure-window tests. |

### Review findings

- **Low · operational limitation.** The V16 upgrade test verifies a drained fixture and compares authoritative rows. A deployment operator still coordinates the pause and drain across instances before activation. [Cutover](../../../../docs/phases/5.5.md#activation-and-rollback)
- **Low · accepted design limitation.** A replacement simulator cannot recover facts lost with the original process. An unresolved hold remains active, and diagnostics expose the reconciliation reason. [ADR 0020](../../../../docs/adr/0020-payment-outcome-recovery.md)
- Reviewed the Kotlin boundary, Spring configuration, lock order, permissions, stale claims, unknown commits, and independent Ledger reconstruction. No defects remained in the verified scenarios.

Implementation was reviewed and the archive was approved on 2026-12-04. Learner evidence is pending.

## Archive review

- Human archive approval received on 2026-12-04. All 13 implementation tasks and all planning artifacts were complete.
- The [acceptance evidence](../../../../docs/phases/5.5.md#acceptance-evidence) maps PR-01 through PR-34 to 23 recovery tests rerun against PostgreSQL 17.12 and separate authenticated simulator JVMs over HTTP where provider behavior is involved. The focused run passed 26 tests including Modulith checks and ran Detekt. The implementation clean build passed 299 tests.
- Compared [module ownership and database relationships](../../../../docs/architecture.md), the [dispatch window](../../../../docs/architecture-workflows.md#payment-intent-and-provider-evidence), and the [recovery workflow](../../../../docs/architecture-workflows.md#payment-outcome-recovery) with [V17](../../../../src/main/resources/db/migration/V17__payment_recovery.sql), the [worker](../../../../src/main/kotlin/com/finops/payment/internal/recovery/PaymentRecoveryWorker.kt), the [runtime grants](../../../../scripts/grant-payment-recovery-runtime.sql), and the [diagnostics grants](../../../../scripts/grant-payment-recovery-diagnostics.sql). All 13 Mermaid diagrams rendered, and local paths and anchors resolved.
- The [canonical payment recovery spec](../../../specs/payment-recovery/spec.md) preserves all eight requirements and 34 scenarios. [ADR 0020](../../../../docs/adr/0020-payment-outcome-recovery.md) records the approved boundaries and [the runbook](../../../../docs/phases/5.5.md#activation-and-rollback) records the coordinated deployment cutover. Learner evidence is pending.
