# Phase 5.4 tasks

Implementation starts after explicit approval of the [design](design.md). Scenario IDs refer to the [settlement and reversal delta](specs/payment-settlement-and-reversals/spec.md).

## 1. Financial schema, constraints, and privileges

- [x] 1.1 Add a forward Flyway migration for new lifecycle shapes, the immutable outcome receipt, reversal confirmation, applied reversal, and the two journal classifications. Enforce reciprocal linkage and preservation of historical data. Verify the migration against V15 records with unapplied success and rejection evidence and active holds (PS-26 through PS-29, PS-32). Update the PostgreSQL relationships diagram from the final constraints.
- [x] 1.2 Add guarded recording and apply operations and least-privilege execute grants. Exercise the dedicated runtime role and otherwise valid SQL journal assembly to prove that direct mutations, orphan journals, missing evidence, incompatible hold states, invalid legs, and incomplete commits fail atomically (PS-01, PS-26 through PS-29). Use independent PostgreSQL reads to compare pre- and post-failure state.

## 2. Internal outcome application

- [x] 2.1 Implement trusted outcome apply from committed terminal evidence. Post exact EUR settlement legs through Ledger and consume the full hold in the same commit, or release the hold and reject without posting. Verify unavailable or mismatched evidence, success and rejection on blocked sources, exact amounts, and independent booked and available balance checks (PS-01 through PS-06, PS-09).
- [x] 2.2 Verify outcome apply duplicate-first behavior, stale versions on first apply, mismatching evidence identities, and races between matching requests. Inject failures around hold, journal, and lifecycle changes. Use barriers to verify both commit orders with an ordinary debit and no released-but-unposted funds (PS-07, PS-08, PS-10 through PS-13). Update the outcome application workflow with the validated transaction and evidence boundaries.

## 3. Pinned reversal lookup and confirmation

- [x] 3.1 Implement the authenticated read-only v1 reversal lookup against the original pinned instance. Run a separate simulator over real HTTP and put advancement and confirmation generation in the test harness. Verify strict response validation, unavailable and replacement processes, and absence of normal simulator reversal mutation controls (PS-14, PS-15, PS-19).
- [x] 3.2 Implement trusted lookup orchestration and guarded recording of the first matching confirmation. Use PostgreSQL and HTTP to verify authority, settlement prerequisite, exact replay, global UUID collision, conflicting details for one payment, and preservation of stored confirmation after mismatches or adapter failure. Independently prove no financial lock or transaction spans HTTP (PS-01, PS-14 through PS-18). Update the reversal lookup and evidence workflow.

## 4. Internal reversal application and transaction retries

- [x] 4.1 Apply a verified full reversal through Ledger's exact inverse journal. Persist one immutable reversal record and terminal `REVERSED`. Verify original settlement and hold retention, credits to blocked accounts, range failures on either balance with durable confirmation for retry, and rejection before settlement or without matching confirmation (PS-16, PS-20 through PS-22, PS-24).
- [x] 4.2 Verify duplicate-first reversal replay with stale versions, competing apply calls, rollback between writes, and preservation of the original outcome receipt after reversal. Use PostgreSQL barriers and independent reconstruction of balances and hold effects (PS-11, PS-23 through PS-25). Update the reversal workflow with the verified effect and record links.
- [x] 4.3 Reuse the three-attempt confirmed-abort retry boundary for both apply operations. With real PostgreSQL, exercise a deadlock, serialization SQLSTATE, budget exhaustion, fresh transaction after cleanup, and non-retryable failures. Inject lost commit or rollback responses and verify no automatic retry without confirmation (PS-30, PS-31).

## 5. Activation, verification, and review

- [x] 5.1 Verify disabled apply, absence of routes or polling, and coordinated grant and reader activation. Document the compatibility requirement and rollback procedure. Verify representative V15 history, evidence, and holds survive upgrade and an authorized caller can apply preserved evidence after activation (PS-01, PS-32, PS-33). Record the approved design in a new ADR with links to the related ADRs.
- [x] 5.2 Run focused and full Gradle verification with PostgreSQL, a separate simulator HTTP process, related regressions, and Modulith. Run strict OpenSpec validation. Map every acceptance scenario to an observed result. Compare architecture prose and diagrams with the final code, permissions, migrations, and tests, then render affected Mermaid blocks and verify local links.
- [x] 5.3 Update phase progress and create the learning walkthrough, exercises, and unanswered knowledge check. Record review findings with severity and source references. Keep learner evidence pending.

## Archive review

- Human archive approval received on 2026-12-04. All 12 implementation tasks were complete.
- The [acceptance evidence](../../../../docs/phases/5.4.md#acceptance-evidence) maps all 33 scenarios to the focused rerun. It passed 84 tests, including 25 Phase 5.4 tests using PostgreSQL 17.12 and a separate simulator JVM over HTTP where applicable. The implementation clean build passed 276 tests.
- Compared the [module and database diagrams](../../../../docs/architecture.md), the [outcome workflow](../../../../docs/architecture-workflows.md#payment-intent-and-provider-evidence), and the [reversal workflow](../../../../docs/architecture-workflows.md#payment-reversal-confirmation-and-application) with [V16](../../../../src/main/resources/db/migration/V16__payment_settlement_and_reversals.sql), [runtime grants](../../../../scripts/grant-payment-settlement-runtime.sql), the [apply entry points](../../../../src/main/kotlin/com/finops/payment/internal/settlement/PaymentSettlementService.kt), and the [HTTP integration tests](../../../../src/test/kotlin/com/finops/payment/PaymentReversalLookupTest.kt). All 12 Mermaid diagrams rendered and local links resolved. Verification used an isolated V15 upgrade and fixture-generated reversal confirmations.
- The [canonical payment settlement and reversals spec](../../../specs/payment-settlement-and-reversals/spec.md) preserves all nine requirements and 33 scenarios. [ADR 0019](../../../../docs/adr/0019-payment-settlement-and-reversals.md) retains the accepted decisions. Learner evidence is pending.
