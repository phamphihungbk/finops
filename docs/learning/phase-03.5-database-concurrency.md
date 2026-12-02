# Phase 3.5 — Database concurrency

Learning completion requires learner evidence. The [implementation record](../implementation-progress.md#phase-35-verification) tracks engineering checks separately.

## Objectives

- Explain why the Account lock protects lifecycle eligibility and why Ledger locks balances before checking funds.
- Trace a failure from the Kotlin callback through Spring's transaction manager and the retry boundary.
- Use PostgreSQL transaction IDs, lock observations, and independent ledger reconstruction to verify atomicity.
- Compare stale writes, pessimistic locking, optimistic conflict detection, conditional updates, and PostgreSQL isolation.

## Guided walkthrough

1. [TransferService](../../src/main/kotlin/com/finops/transfer/TransferService.kt) uses an intercepted `NEVER` entry point and validates inputs. The programmatic retry path executes the same immutable actor and command on every attempt. Account and Ledger run on the transaction-bound JVM thread.
2. [PostgresAccountRepository](../../src/main/kotlin/com/finops/account/internal/PostgresAccountRepository.kt) acquires customer rows in PostgreSQL UUID order. [LedgerTransfers](../../src/main/kotlin/com/finops/ledger/LedgerTransfers.kt) checks the source balance while holding both projection locks. A retry rereads the account state and balance.
3. [TransferTransaction](../../src/main/kotlin/com/finops/transfer/internal/TransferTransaction.kt) creates a callback per attempt. The synchronization records rollback completion. The outer loop reads it after `TransactionTemplate.execute` has unwound. A wrapped JDBC failure contributes a SQLSTATE while the original exception remains available to the caller. The thread sleeps only between transactions.
4. [V4](../../src/main/resources/db/migration/V4__project_ledger_balances.sql) updates the projections as part of the journal seal. The rollback test aborts after sealing and checks the failed attempt's rows and balances from a separate session before the next attempt begins. PostgreSQL may reuse a pooled session's PID for several transactions. Transaction IDs identify the individual attempts. [PostgreSQL transaction ID functions](https://www.postgresql.org/docs/17/functions-info.html#FUNCTIONS-PG-SNAPSHOT)
5. [PostgresConcurrencyComparisonTest](../../src/test/kotlin/com/finops/transfer/PostgresConcurrencyComparisonTest.kt) uses a disposable counter to isolate concurrency behavior from journal rules. Read Committed can overwrite a concurrent update when the new value came from an earlier read. Row locks serialize the read and write. An optimistic predicate can reject a stale value. An atomic decrement can recheck available funds in one statement. Repeatable Read and Serializable reject the conflicting stale write in this fixture. Serializable also handles anomalies that involve multiple rows.

## Exercises

1. **Trace retry cleanup.** Run `./gradlew test --tests '*TransferRetryIntegrationTest'`. Read the transaction listener in the test. Draw the order of `beforeBegin`, `afterBegin`, PostgreSQL abort, Spring cleanup, and the next `beforeBegin`. What would a retry inside the callback do to that timeline?
2. **Observe a deadlock.** In the disposable database, run the two-session test under a debugger. Inspect `pg_blocking_pids` while the waits are active. Which lock is the transfer waiting for, and which one does it still hold? How does normal lock ordering avoid the cycle?
3. **Compare concurrency controls.** Run `./gradlew test --tests '*PostgresConcurrencyComparisonTest'`. Predict which strategies apply both debits and which reject a contender, then compare the results. How would a policy that spans two Account rows change the experiment?
4. **Verify conservation under retry.** Run the rollback boundary test. Trace the business reference into the transfer and two journal lines. Compare each projection with a signed sum of postings. How can two database attempts still produce one financial effect?
5. **Explore ambiguous completion.** Follow the exception chain from `TransferTransaction` to the HTTP adapter. Compare a confirmed abort with a connection failure during commit. Which evidence would Phase 3.6 need to replay an authorized caller's result?

## Knowledge check

1. Why does retrying inside the transaction callback fail to recover from a PostgreSQL abort?
2. What does Spring's rollback-completion status establish, and what can a database observer establish independently?
3. Why can a lock timeout and a deadlock both yield temporary unavailability with different retry behavior?
4. How would write skew differ from the stale-write race in the counter test?
5. Why does a new transaction revalidate account status, currency, and funds?
6. Which constraint keeps a competing submission from posting twice across retry?
7. How do you handle the JVM interrupt flag when a worker is interrupted between attempts?
