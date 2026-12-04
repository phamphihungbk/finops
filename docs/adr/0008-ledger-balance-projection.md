# ADR 0008 — Ledger balance projection and repair

Status: Accepted after explicit Phase 3.3 design approval.

## Semantics and ownership

Ledger owns authoritative sealed postings and a derived PostgreSQL balance projection. Account owns customer identity, ownership, and lifecycle. Credit-normal customer deposit liabilities book credits less debits. Debit-normal assets book debits less credits. Customer booked and available balances must be nonnegative. System balances may be signed. All stored balances are within the symmetric Money bounds.

Available balance equals booked balance less active reservations. Phase 3.3 has no holds, so available is a direct derivation of booked. Future reservations will reduce availability until release or settlement. They will leave booked unchanged until an actual posting settles the amount. An available balance is a funds measurement. Lifecycle eligibility is checked separately by financial operations.

`finops.ledger_account_balance` has a primary and foreign key on ledger-account UUID, `BIGINT` booked minor units, and a modification timestamp. Currency, classification, and customer association come from immutable ledger metadata. The table stores neither independent available state nor a concurrency version. Customer association uniqueness and the projection primary key support a bounded lookup. No liability for a verified owner means there can be no associated postings, so the read returns zero. An existing liability with no projection is an integrity failure.

## Writes and database permissions

[V4](../../src/main/resources/db/migration/V4__project_ledger_balances.sql) installs projection logic in PostgreSQL. The existing Spring transaction holds the Account eligibility lock and reserves the journal reference before provisioning or posting. The transition to sealed first passes the V3 guard. The V4 trigger aggregates positive and negative signed posting effects by ledger account, in increasing ledger-account UUID order. It locks every affected projection row, including those with a zero net movement. PostgreSQL adds each wide delta to the current row and narrows only after checking the final bounds and customer nonnegativity. A zero delta leaves the stored timestamp unchanged. A failure during any step rolls back journal, postings, provisioning, and all projection changes.

A Kotlin-only updater could omit a path that seals through authorized SQL. Attaching the updater to the one-way database seal covers both jOOQ and those SQL writers. Duplicate journal references do not reach the seal transition twice. Ordinary PostgreSQL lock waits serialize concurrent deltas on a row. A deterministic order limits deadlocks among projection updates within a journal. Multi-journal and multi-account orchestration still need a shared ordering discipline and retry policy. A shared cash account is a write hot spot. [PostgreSQL Read Committed](https://www.postgresql.org/docs/17/transaction-iso.html) · [Wide SQL sums](https://www.postgresql.org/docs/17/functions-aggregate.html)

The deployed [runtime grants](../../scripts/grant-ledger-runtime.sql) give the dedicated non-owning role projection SELECT only. Migration-owned triggers initialize and change the projection, using a fixed search path and schema-qualified references. The migration revokes public execute privileges on these functions. The local convenience setup runs under the migration owner, which can deliberately alter projection data and schema. Use the restricted runtime setup for enforceable separation of duties. [PostgreSQL function security](https://www.postgresql.org/docs/17/sql-createfunction.html)

## Initialization, verification, and repair

V4 takes locks before backfilling all ledger accounts from sealed postings, with zero for empty accounts. A projection total beyond Money's range or a negative customer total makes the migration fail atomically. V3 still permits historical journal totals wider than a Long. V4 constrains the resulting balance of each projected account. Ledger history remains intact on a rejected upgrade. Plan the migration after pausing and draining writers. Ledger accounts created after V4 get zero from their insert trigger, in the provisioning transaction.

[Verification](../../scripts/verify-ledger-balances.sql) compares the projection with independent credit and debit aggregates in a single read-only statement snapshot. Missing projections appear with NULL stored value. [Rebuild](../../scripts/rebuild-ledger-balances.sql) is a maintenance-only script. Run it as the migration owner after pausing and draining financial writers. It takes table locks before reading committed history at Read Committed and bounds lock acquisition to five seconds per lock. Readers can continue. The script inserts missing or changes mismatched rows in one transaction. Repeating it on consistent data leaves values and timestamps unchanged. A lock timeout or invalid reconstructed total rolls back the repair. [PostgreSQL table locks](https://www.postgresql.org/docs/17/sql-lock.html)

## Reads and alternatives

The Ledger-owned balance endpoint calls an Account ownership query through the public module API. The owner check and projection read share a read-only repeatable-read snapshot. Unknown accounts and accounts belonging to someone else return the same 404. A booked result carries the account ID and fixed-scale Money strings. A blocked owner can still read. The endpoint exposes only current balance. Effective-time history dates economic events. Recorded-time history dates recording. Backdating would alter effective-time history, so a future historical API must state its cut-off semantics.

Aggregating on every read accesses append-only history directly, but touches more rows as individual histories grow. A synchronous projection maintains immediate consistency and reduces read work at the cost of extra updates and locking. Asynchronous events require lag, order, and replay policies and can expose stale funds. A materialized view is current when refreshed. Concurrent refresh does not make it transactional with each posting. No asynchronous projection, cache, event stream, or separate Balance module is needed. See the [measured comparison](../learning/phase-03.3-balance-management.md#query-performance).

## Transfer funds check

Phase 3.4 locks the two customer projections in ledger-account UUID order and checks the current booked balance before sealing. The restricted role uses a dedicated lock-and-read function. The V4 seal remains the projection writer and validates the final nonnegative and signed range bounds. See [ADR 0009](0009-internal-transfer-transaction.md).

[ADR 0017](0017-balance-reservations.md) applies these boundaries to payment reservation, cancellation, and hold-aware debits.
