# Phase 5.2 learning — Balance reservations

Learner evidence is pending. The [phase evidence](../phases/5.2.md#acceptance-evidence) records implementation verification separately.

## Outcomes

- Explain why a reservation is a commitment of available funds while a booked debit requires a balanced sealed journal.
- Trace a lock wait through Read Committed, the next statement's snapshot, and a commit or rollback.
- Distinguish an exact duplicate, a stale version, a rejected debit, and an unknown commit outcome.

## Walkthrough

1. Start at [PaymentService](../../src/main/kotlin/com/finops/payment/PaymentService.kt). The intercepted entry point rejects an ambient transaction. The attempt owns the JDBC connection through Spring and delegates to [LedgerReservations](../../src/main/kotlin/com/finops/ledger/LedgerReservations.kt). Kotlin uses a typed result for expected business rejections while SQL failures propagate to the transaction boundary.
2. Follow [V14](../../src/main/resources/db/migration/V14__balance_reservations.sql) from actor and source lookup to the Account, balance, and Payment locks. Compare the duplicate branches with the expected-version branch. Verify how the held amount comes from the immutable intent and why a blocked account can still cancel.
3. Compare [balance reads](../../src/main/kotlin/com/finops/ledger/internal/LedgerBalanceQuery.kt), [LedgerTransfers](../../src/main/kotlin/com/finops/ledger/LedgerTransfers.kt), and the journal seal in V14. A read returns one coherent snapshot. A debit decision reads the current active sum after the lock. The seal defends the same floor when SQL performs the write directly.
4. Trace [RetryingTransaction](../../src/main/kotlin/com/finops/shared/RetryingTransaction.kt) through Spring's completion callback and template exit. The retry uses the original command and begins after rollback and resource cleanup. [Retry tests](../../src/test/kotlin/com/finops/payment/BalanceReservationRetryTest.kt) witness transaction IDs from a separate session.
5. Read the [settlement fixture](../../src/test/kotlin/com/finops/payment/BalanceReservationConsumptionTest.kt). It stages consumption and a synthetic journal in one PostgreSQL transaction. Identify where the invariant waits for commit and why another debit cannot observe the hold disappearing without the booked posting.

## Exercises

1. Run the hold-versus-transfer cases with `./gradlew test --tests '*BalanceReservationConcurrencyTest'`. Note the booked and available values in each winner order. Then construct a case where both effects fit exactly and explain why the result remains valid in both orders.
2. In a disposable PostgreSQL instance, pause a debit transaction at a balance lock while another session commits a hold. Observe `pg_blocking_pids` and compare the hold aggregate before and after the wait. Investigate which query can observe the committed hold.
3. Follow the [restricted-role tests](../../src/test/kotlin/com/finops/payment/BalanceReservationDatabaseTest.kt). Compare the expected error from directly mutating a hold with the error from a valid journal shape whose debit consumes reserved funds. Identify which guard produces each result.
4. Introduce a failure after the fixture seals its journal and use a separate session to inspect Payment, hold, and posting state. Expect the original state after rollback. Explain why a single-session assertion before rollback would be insufficient.
5. Compare a retry after a confirmed abort with a retry after a lost response. Reproduce both in the [retry suite](../../src/test/kotlin/com/finops/payment/BalanceReservationRetryTest.kt) and identify what evidence the caller and database can each observe.

## Knowledge check

1. What happens to booked and available funds on reserve, explicit cancellation, and consumption?
2. Which transactions serialize on the same projection lock, and when do they read the hold sum?
3. Why must PostgreSQL enforce the hold floor at the journal seal?
4. Why does duplicate-first processing still require an ownership check?
5. What can the caller conclude from an unknown commit outcome?
6. Why can a pending or ambiguous provider result retain an active hold indefinitely?
7. How do a successful settlement debit and its hold consumption preserve availability at commit?

## Next phases

Phase 5.3 adds provider I/O outside the financial transaction. Phase 5.4 owns production settlement and confirmed rejection release. Phase 5.5 resolves unknown provider outcomes using durable recovery. [Roadmap](../roadmap.md)
