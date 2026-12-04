# Phase 5.2 tasks

Implementation starts after explicit approval of the [design](design.md). Scenario IDs refer to the [balance reservations delta](specs/balance-reservations/spec.md).

## 1. Hold and database boundaries

- [x] 1.1 Add a forward Flyway migration for Ledger-owned hold identity, status, active-hold indexing, and commit-time Payment linkage. Add guarded entry points and least-privilege grants. Verify normal-role access and denied direct mutation, and use real PostgreSQL fixtures to reject missing, orphaned, duplicate, mismatched, or incompatible paired states (BR-20, BR-21). Update the PostgreSQL relationships diagram and check its keys and links against the migration.
- [x] 1.2 Enforce the hold floor in the existing journal seal path and require fresh post-lock state on the affected SQL write paths. Use otherwise valid permitted SQL to show the seal cannot bypass the floor, including a writer that starts before a hold commits and an attempt using a stale isolation snapshot. Verify atomic rollback of journal, business data, and booked projection (BR-22). Record the database guarantee and permission boundary in the affected architecture and invariant sections.

## 2. Internal reservation and cancellation

- [x] 2.1 Add Payment reserve and cancel orchestration through Ledger's public API. Validate current owner before any state disclosure, take locks in the agreed order, and require matching version for state changes. Verify exact hold creation, account eligibility after lock acquisition, insufficient funds with retry, stale version rejection, duplicate-first replay, concurrent same-payment reserve, and rollback between writes and after both writes (BR-01 through BR-08).
- [x] 2.2 Verify cancellation on active and blocked accounts, repeated and concurrent cancellation, terminal-state behavior for delayed reserve, and rejection of cancellation for `CREATED` and `SUBMISSION_STARTED`. Use held payment fixtures to verify that elapsed time, unresolved outcomes, and recording terminal evidence do not release funds. Prove cancellation rollback preserves the active hold. Verify the app exposes neither Payment routes nor a production dispatch, settlement, or submitted-payment release command (BR-09 through BR-14, BR-29). Adapt V13-era submitted test fixtures to the new invariants.
- [x] 2.3 Verify the Payment → Ledger business dependency with Spring Modulith. Update the ownership table and module dependency diagram, and extend the Payment workflow diagram for reserve, duplicate handling, cancellation, and the deferred provider transitions. Compare the diagrams with the module APIs and transaction tests.
- [x] 2.4 Implement the three-attempt Read Committed transaction boundary and reuse the established retry rules. Induce real PostgreSQL aborts and use independent sessions to show prior rollback, cleanup, and a fresh transaction before retrying. Check revalidation after lock reacquisition, attempt exhaustion, non-retryable failures, unconfirmed rollback, and unknown commit outcomes for reserve and cancel (BR-26, BR-27).

## 3. Available funds and competing financial writes

- [x] 3.1 Derive owned balance responses from booked and active holds in the same snapshot. Verify ownership, unchanged response fields, held and released amounts, zero for an owned unfunded account, and the missing-projection integrity failure. Apply the hold-aware debit check to transfers and reversals. Verify exact-funds and booked-credit range boundaries (BR-15, BR-19). Update the affected Ledger balance and transfer/reversal workflow notes.
- [x] 3.2 Use explicit barriers and separate PostgreSQL sessions for distinct holds and for hold-versus-transfer and hold-versus-reversal in both commit orders. Assert the winner, the loser's business result, and absence of partial journals, reversal or replay records, and outbox writes. Independently reconstruct booked from sealed postings and available from persisted active holds after both successes and rejections (BR-16 through BR-18).

## 4. Consumption contract and cutover

- [x] 4.1 Add isolated PostgreSQL settlement fixtures that use real sealing, projection, and hold constraints. Verify matched, wrong-term, missing, repeated, and reused-debit cases, rollback after provisional consumption and sealing, and both commit orders against a competing debit. Check that production grants and source classifications cannot invoke the fixture path (BR-23 through BR-25, BR-29). Document the verified consumption boundary in the architecture workflow without defining the Phase 5.4 clearing model.
- [x] 4.2 Exercise the forward upgrade using a representative V13 database with existing payments, journals, transfers, reversals, and outbox history. Check their preservation, expected role grants, and consistent post-upgrade balances. Document and validate the stop/drain/migrate/deploy/resume sequence and rollback limits before the first hold (BR-28). Add the reservation ADR and link it from the related ADRs.

## 5. Integrated verification and review evidence

- [x] 5.1 Run focused tests and a clean Gradle build with real PostgreSQL, including existing Ledger, Transfer, Payment, architecture, and invariant regressions. Run strict OpenSpec validation. Map every scenario to observed evidence in the phase record, report limits, and update implementation progress independently of learning.
- [x] 5.2 Compare the final implementation, grants, verification evidence, and ADRs with the affected documentation. Render the changed Mermaid diagrams and resolve links. Add the learning walkthrough, exercises, and unanswered knowledge check, keep learner evidence pending, and record independent review findings with severity and source references.

## Archive review

- Human archive approval received on 2026-12-04. All 12 implementation tasks were complete.
- The [acceptance evidence](../../../../docs/phases/5.2.md#acceptance-evidence) maps all 29 scenarios. The pre-archive rerun passed 34 tests on the focused suite, including 28 Phase 5.2 tests using PostgreSQL 17.12 and three Modulith checks. The implementation clean build passed 227 tests.
- Compared the [module and database diagrams](../../../../docs/architecture.md), the [reservation workflow](../../../../docs/architecture-workflows.md#payment-reservation-and-cancellation), and [ADR 0017](../../../../docs/adr/0017-balance-reservations.md) with the final [Payment entry point](../../../../src/main/kotlin/com/finops/payment/PaymentService.kt), [Ledger reservation API](../../../../src/main/kotlin/com/finops/ledger/LedgerReservations.kt), [V14 migration](../../../../src/main/resources/db/migration/V14__balance_reservations.sql), [runtime grants](../../../../scripts/grant-balance-reservations-runtime.sql), and integration tests. All 11 Mermaid diagrams rendered and local links resolved. The cutover evidence covers an isolated V13 upgrade. Consumption remains fixture-only.
- The [canonical balance reservations spec](../../../specs/balance-reservations/spec.md) preserves all seven requirements and 29 scenarios. Learner evidence is pending.
