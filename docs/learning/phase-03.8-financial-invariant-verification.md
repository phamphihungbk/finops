# Phase 3.8 — Financial invariant verification

**Learning status** — Pending learner evidence.

## Objectives

- Reproduce and shrink a failing mixed financial history without carrying state between samples.
- Derive expected balances from commands and reconstruct actual balances from sealed postings.
- Explain how PostgreSQL row locks determine which operations can commit.
- Show that a failed attempt rolled back before retry, even after its journal was sealed.

## Source walkthrough

1. [FinancialInvariantIntegrationTest.kt](../../src/test/kotlin/com/finops/transfer/invariants/FinancialInvariantIntegrationTest.kt) runs bounded Kotest samples from seeds 381–383 inside JUnit. Each sample has a fixed prefix to exercise known outcomes followed by a generated tail. The prefix repeats a transfer and reversal after a rejection once funds are available. Commands refer to logical accounts, references, keys, and elapsed time. The fixture maps them to fresh PostgreSQL identities, including during shrinking. Seed 384 deliberately fails to check that shrinking reruns against fresh data and emits the seed, operation index, and logical trace.
2. [MixedFinancialModel.kt](../../src/test/kotlin/com/finops/transfer/invariants/MixedFinancialModel.kt) uses a sealed Kotlin command interface with exhaustive `when` branches, data classes for value equality, and JVM `BigInteger` for aggregate minor units. The model advances from the command and its own state. The [history adapter](../../src/test/kotlin/com/finops/transfer/invariants/InvariantHistory.kt) uses production money and identities only when invoking services or matching their persisted receipts. Model balances, eligibility, and expected legs come from test code. Logical references are unique across actors in these histories apart from the deliberate repetitions within an actor's scope.
3. [InvariantSnapshot.kt](../../src/test/kotlin/com/finops/transfer/invariants/InvariantSnapshot.kt) opens a separate JDBC session and reads six tables in one read-only Repeatable Read transaction. Under Read Committed, separate queries could read across different commits. The reader sorts raw rows for stable comparisons, groups posting lines by journal and currency, and uses the debit-normal sign for cash and credit-normal sign for customer deposits. It compares all resulting balances with projections, treating a missing projection as an integrity failure. The command model also checks expected identities, exact legs, and counts, so it catches a balanced but incorrect effect whose projection agrees with it.
4. [FinancialInvariantSchedulesTest.kt](../../src/test/kotlin/com/finops/transfer/invariants/FinancialInvariantSchedulesTest.kt) submits each writer on its own JVM thread and Spring transaction. An independent session observes `pg_blocking_pids` before the test releases the account lock or allows a duplicate to commit. JDK latches establish the retry handoff. Timeouts bound barrier and future waits. The retry listener checks the Spring thread for a bound transaction and the database for the previous transaction ID's status before allowing the retry to begin.
5. The deferred test trigger runs after a sealed journal and its projection writes are visible inside the writer transaction. The database can still abort the entire operation at commit. A separate observer compares full committed state before and after the exception. The assembly test uses an earlier fault at the second posting insert. Both retry the same logical operation after the trigger is removed.

## Accounting and runtime decisions

| Check | What it establishes |
| --- | --- |
| Conservation | Funding moves synthetic cash and total customer deposits by the same amount. A transfer or reversal redistributes deposits and leaves their total and shared cash unchanged. |
| Independent checks | The raw-posting check catches projection drift. The command model catches balanced, internally consistent data that describes the wrong business effect. The suite deliberately exercises both failure cases. |
| Immutability and exact inverse | Across snapshots, previously committed history rows remain identical. A successful reversal links to one original transfer and has exactly its opposite postings at each original line number. |
| Rollback and replay | In the duplicate race, the first transaction is confirmed aborted before retry. The retry then waits for a competing submission and returns the winner's committed receipt. |
| Coverage bounds | The cases use EUR paths, three fixture customers, finite seeds, and selected schedules. The mixed wave checks one observed queue order. Confirmed faults use PostgreSQL test triggers. Ambiguous network outcomes, workload performance, and exhaustive scheduling are outside this evidence. |

The tests exercise the Account-then-Ledger lock and retry contract, immutable transfer replay identity, and reversal linkage. See [ADR 0010](../adr/0010-postgresql-transfer-concurrency.md), [ADR 0011](../adr/0011-transfer-idempotent-replay.md), and [ADR 0012](../adr/0012-transfer-reversals.md).

## Exercises

Use Java 21 and Docker. Run `./gradlew test --tests '*FinancialInvariant*Test' --rerun-tasks` after each local edit. Inspect Gradle's test report or `build/test-results/test` when an assertion fails.

| Exercise | Instructions and files | Expected observation and question |
| --- | --- | --- |
| Reproduce and shrink | In [FinancialInvariantIntegrationTest](../../src/test/kotlin/com/finops/transfer/invariants/FinancialInvariantIntegrationTest.kt), add a deliberate failing predicate to the generated portion and run the focused suite twice. Capture the smallest trace found and replay its commands directly with a fresh fixture. | The logical trace reproduces even though fixture UUIDs differ. Which dependency on an earlier transfer limits how far a trace can shrink? |
| Compare the oracles | In the negative control of [FinancialInvariantIntegrationTest](../../src/test/kotlin/com/finops/transfer/invariants/FinancialInvariantIntegrationTest.kt), temporarily remove one check at a time. Try projecting the same incorrect amount as the modified journal. | One oracle can pass a valid-looking but wrong business effect. Which assertions identify its business identity and amount? |
| Investigate visibility | Use two PostgreSQL sessions in a disposable test database. Recreate the observer timing in [InvariantSnapshot](../../src/test/kotlin/com/finops/transfer/invariants/InvariantSnapshot.kt), reading before and after a writer commits while the first session remains open. Repeat with Read Committed. | The isolation levels differ in when a new commit becomes visible. Which cross-table comparisons need a single snapshot? |
| Change the schedule | In [FinancialInvariantSchedulesTest](../../src/test/kotlin/com/finops/transfer/invariants/FinancialInvariantSchedulesTest.kt), queue reversal before the spend. Adjust the test expectations and model ordering for the new barriers. | One operation sees different available funds. Which final states distinguish the two serial executions? |
| Inspect a rollback | Set a breakpoint at the retry observer in [FinancialInvariantSchedulesTest](../../src/test/kotlin/com/finops/transfer/invariants/FinancialInvariantSchedulesTest.kt). Inspect the failed transaction ID, Spring thread resources, and duplicate worker state. | The failed attempt has no committed rows before the duplicate enters. What evidence would be unavailable after a real connection loss during commit acknowledgment? |
| Add a replay property | Extend the fixed prefix in [FinancialInvariantIntegrationTest](../../src/test/kotlin/com/finops/transfer/invariants/FinancialInvariantIntegrationTest.kt) to resubmit a committed reversal beyond its ordinary eligibility deadline. | The same key still resolves to its committed identity. Which parts of the snapshot establish that replay had no additional effect? |

## Interview questions

1. How can a reproducible seed still produce failures that are difficult to shrink?
2. Which financial defect can survive exact debit-credit equality and projection reconciliation?
3. Why use `BigInteger` for an oracle when each PostgreSQL posting is a `BIGINT`?
4. Which read anomaly could turn two correct PostgreSQL queries into a false discrepancy?
5. What does Spring's transaction listener establish, and what must a separate database session establish?
6. How do you show that a retry and its duplicate actually contended on a PostgreSQL lock?
7. At what transaction phase do sealed postings and projected balances become visible to other sessions?
8. Which evidence distinguishes a known rollback from an ambiguous commit, and what does each permit the caller to do?

## Further reading

Use the [Phase 3.8 evidence](../phases/3.8.md), [financial invariants](../financial-invariants.md), [Phase 3.5 concurrency walkthrough](phase-03.5-database-concurrency.md), and [Phase 3.7 reversals walkthrough](phase-03.7-transfer-reversals.md).
