# Phase 5.3 tasks

Implementation starts after explicit approval of the [design](design.md). Scenario IDs refer to the [simulated provider integration delta](specs/simulated-provider-integration/spec.md).

## 1. Guarded PostgreSQL submission and evidence

- [x] 1.1 Add forward schema and least-privilege guards for committed start, instance pin, invocation ownership, and sequential attempt allocation. Verify V14 upgrade with existing intents and holds, permanent state after commit, rollback, and denied direct Payment or hold writes. Use the ordinary runtime role and check the permitted write paths (PI-05, PI-06, PI-10 through PI-12, PI-32). Update the PostgreSQL relationships diagram from the migration.
- [x] 1.2 Verify start eligibility under ordered locks. Use independent PostgreSQL sessions and barriers to prove both orders for start versus cancellation and blocking, plus competing starts and owner checks before duplicate disclosure. Check version, active hold, exact original intent, and unchanged financial history (PI-06 through PI-10). Update the reservation and cancellation workflow to show where cancellation authority ends.
- [x] 1.3 Add the short evidence transaction using the locked current version and existing revision guards. Reject unallocated attempt numbers. Use PostgreSQL to verify reordered observations, no-op duplicates, preserved confirmed evidence, separate timeouts, storage failure, and no new booked, hold, or outbox effect for accepted terminal evidence (PI-27 through PI-32).

## 2. Separate authenticated simulator and adapter

- [x] 2.1 Wrap the existing simulator semantics in the separate authenticated v1 HTTP process. Test authentication on all three endpoints, strict request validation, instance pin checks before binding, immutable request binding, status read-only behavior, and absence of fault or advancement endpoints from the normal process (PI-13, PI-14, PI-16, PI-19, PI-20).
- [x] 2.2 Implement FinOps identity, pinned submit, and read-only status adapter using the configured origin and credential. Test strict snapshot validation and wire-field minimization over real HTTP, with no credential or raw payload logging. Keep lookup independent of application recovery (PI-04, PI-14, PI-15, PI-19, PI-33). Update the system context diagram from the real process and adapter boundary.
- [x] 2.3 Implement and verify default-off activation and validated settings for URL, credential, timeout, retry, and concurrency. Check startup without a simulator with the integration disabled, failure on incomplete enabled config, and continued absence of a customer-facing Payment endpoint (PI-01, PI-02).

## 3. Bounded dispatch and failure windows

- [x] 3.1 Wire the owner-authorized coordinator, fail-fast admission, monotonic deadline, and cancellation checkpoints around the guarded database operations. Use a blocked simulator and independent SQL observers to prove capacity rejects before allocation and the attempt allocation commits before handoff. Verify no transaction or financial lock spans HTTP and an uncertain start or retry allocation sends nothing (PI-03 through PI-05, PI-09 through PI-12, PI-23, PI-25).
- [x] 3.2 Implement the retry allowlist and jittered schedule, safe stop on invalid responses, and provider snapshot termination. Test all allowlisted failures and representative non-retryable failures, deadline clamping and exhaustion, bounded retries, one stable request and pin, and valid pending and terminal responses (PI-21 through PI-24).
- [x] 3.3 Add deterministic process and socket fault controls in the test harness. Verify pre-execution and post-execution response loss, process replacement before first send and after execution, and read-only status with the old pin. Observe execution and binding independently from the FinOps response (PI-16 through PI-20, PI-21).
- [x] 3.4 Verify cancellation before and after handoff, the valid-response boundary, release of admission capacity, and storage failure while recording a retryable result. Prove no additional send after caller cancellation or failed evidence recording. Check sanitized operational outcomes and update the Payment workflow diagram with the verified transaction, retry, and evidence boundaries (PI-03, PI-25 through PI-27, PI-31, PI-33).

## 4. Integration, documentation, and review

- [x] 4.1 Document simulator activation, upgrade and rollback, trust boundaries, and the known recovery gap. Record the approved design in a new ADR and link it from the related ADRs. Verify the default local stack stays independent of simulator availability and run Spring Modulith verification against the final Payment dependencies.
- [x] 4.2 Run focused and full Gradle verification with real PostgreSQL, separate simulator process, and existing regressions, plus strict OpenSpec validation. Map every acceptance scenario to an observed result. Verify affected architecture prose, diagrams, and links against code, migration, configuration, and tests.
- [x] 4.3 Update phase progress and create the learning walkthrough, exercises, and unanswered knowledge check. Record review findings with severity and source references. Keep learner evidence pending.

## Archive review

- Human archive approval received on 2026-12-04. All 13 implementation tasks were complete.
- The [acceptance evidence](../../../../docs/phases/5.3.md#acceptance-evidence) maps all 33 scenarios to the focused rerun. It passed 74 tests, including 24 Phase 5.3 tests using PostgreSQL 17.12 and a separate simulator JVM over HTTP where applicable. The implementation clean build passed 251 tests.
- Compared [system context, ownership, and PostgreSQL relationships](../../../../docs/architecture.md) and the [provider workflow](../../../../docs/architecture-workflows.md#payment-intent-and-provider-evidence) with [V15](../../../../src/main/resources/db/migration/V15__simulated_provider_submission.sql), [runtime grants](../../../../scripts/grant-provider-submission-runtime.sql), the [coordinator](../../../../src/main/kotlin/com/finops/payment/internal/provider/PaymentSubmissionService.kt), [provider settings](../../../../src/main/kotlin/com/finops/payment/internal/provider/ProviderSettings.kt), and the [HTTP integration tests](../../../../src/test/kotlin/com/finops/payment/ProviderIntegrationTest.kt). All 11 Mermaid diagrams rendered and local links resolved. Local process replacement and synthetic fault windows supplied the verification evidence.
- The [canonical simulated provider integration spec](../../../specs/simulated-provider-integration/spec.md) preserves all seven requirements and 33 scenarios. [ADR 0018](../../../../docs/adr/0018-simulated-provider-integration.md) retains the accepted decisions. Learner evidence is pending.
