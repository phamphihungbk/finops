# Phase 3.7 learning guide

Trace a correction from an authorized request to the two customer projections. Explain how PostgreSQL proves the correction was exact and why a repeated HTTP request can succeed without another financial effect.

## Walk through a request

1. Read [TransferReversalController](../../src/main/kotlin/com/finops/transfer/internal/TransferReversalController.kt). Follow the Spring Security gate, issuer and subject extraction, reason validation, and response mapping.
2. Read [TransferReversalService](../../src/main/kotlin/com/finops/transfer/internal/TransferReversalService.kt). Identify the sealed Kotlin result types and exhaustive `when` mappings. Find where the intercepted `NEVER` entry delegates to the transaction template that owns each attempt.
3. Before claiming a reversal, the service locks both Account rows and samples its clock. A Ledger method with `MANDATORY` propagation then locks the projection rows and derives the postings from the original sealed journal. Compare [LedgerTransfers](../../src/main/kotlin/com/finops/ledger/LedgerTransfers.kt) with the forward transfer path.
4. Read [V7](../../src/main/resources/db/migration/V7__transfer_reversals.sql). Contrast uniqueness on original transfer with the admin-scoped request key. At commit, the deferred checks see the complete pair of records. A rollback after seal removes the projection writes and the key as well as the new audit and posting rows.
5. Follow [TransferQueries](../../src/main/kotlin/com/finops/transfer/internal/TransferQueries.kt) to see how a customer view derives its reversal timestamp. Compare the read with the saved creation receipt. For an equivalent transaction callback in a Node backend, the SQL protocol still requires one connection throughout. Spring binds the connection to the transaction thread, so a call through the wrong proxy or an unrelated thread can break that guarantee.

## Exercises

1. Run the exact deadline test in [TransferReversalIntegrationTest](../../src/test/kotlin/com/finops/transfer/TransferReversalIntegrationTest.kt). Inspect the sampled time while the request waits. Explain which attempt can create a reversal at the boundary.
2. On disposable PostgreSQL, alter the SQL fixture to keep the inverse balanced but credit the wrong account. Observe the commit result and compare both projections from another connection.
3. Change the debit race fixture's starting balance and predict the balances when both operations can succeed. Add a test and compare the stored balances to the independent posting sums.
4. Debug a post-seal failure. Find the transaction that observed the uncommitted changes and the connection that verified the rollback. Explain what happens when the original key is resubmitted.
5. Compare a separate immutable correction with a design that stores a reverse status on the original. Identify what each design needs to preserve original receipts and enforce a single correction.

## Interview questions

1. Why does the reversal debit the original recipient's liability?
2. Why should eligibility be checked after waiting for the account locks?
3. What differs between the two unique constraints, and what race does each close?
4. What evidence lets Spring retry after a transient database abort?
5. What can a client do when it cannot tell whether its reversal committed?
6. How would reservations change the funds check?
7. Why can a customer see the reversal timestamp while replay of transfer creation still returns its original receipt?

For further reading, compare [ADR 0012](../adr/0012-transfer-reversals.md) with the [balance projection ADR](../adr/0008-ledger-balance-projection.md). The exercise data is synthetic, and this phase has no reservations or external payment reversals. Learner evidence is pending.
