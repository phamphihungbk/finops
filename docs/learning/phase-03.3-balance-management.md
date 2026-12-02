# Phase 3.3 — Balance management

## Learning objectives

Trace a financial write across an Account lock, journal seal, balance projection, and PostgreSQL commit. Explain booked, reserved, and available funds. Verify a derived projection against immutable history. Compare SQL plans and explain concurrency, failure, and deployment boundaries.

## Domain and ownership

[AccountBalance](../../src/main/kotlin/com/finops/ledger/AccountBalance.kt) is immutable and carries a typed account ID and booked Money. Its constructor rejects negative customer balances. Available derives from booked because current reserved funds are zero. Future holds reduce available while leaving booked unchanged until settlement. An available balance does not establish eligibility to spend. For example, blocked owners can still read their balances.

Ledger keeps authoritative journal postings and maintains the balance projection. Account owns customer identity, ownership, and lifecycle. The projection stores a ledger ID, booked minor units, and update time. It uses the parent ledger account's currency and normal side. Credit-normal liabilities book credits less debits. Debit-normal assets book debits less credits. The customer nonnegative rule does not apply to a system account. See [the projection ADR](../adr/0008-ledger-balance-projection.md).

```mermaid
erDiagram
    ACCOUNT o|--o| LEDGER_ACCOUNT : links
    LEDGER_ACCOUNT ||--o{ LEDGER_POSTING : receives
    JOURNAL_ENTRY ||--|{ LEDGER_POSTING : contains
    LEDGER_ACCOUNT ||--|| LEDGER_ACCOUNT_BALANCE : projects
```

## Funding walkthrough

1. [LedgerService](../../src/main/kotlin/com/finops/ledger/LedgerService.kt) begins or joins a Spring transaction. It locks Account eligibility and claims a unique business reference. A duplicate returns before applying effects.
2. The [ledger repository](../../src/main/kotlin/com/finops/ledger/internal/PostgresLedgerRepository.kt) resolves the simulated cash asset and provisions or reuses the deposit liability. V4 initializes a zero row for a new ledger account. Kotlin validates the journal and jOOQ writes the lines through the same transaction-bound JDBC connection.
3. The [V4 seal trigger](../../src/main/resources/db/migration/V4__project_ledger_balances.sql) activates after the V3 guard accepts the seal. It interprets each posting against the account's normal side, groups multiple lines by account ID, and sums in PostgreSQL numeric. It takes projection row locks in UUID order and adds deltas to the current stored values. It checks bounds and customer nonnegativity before casting. It leaves values and timestamps unchanged for zero deltas.
4. The journal and all affected balances commit together. A posting failure prevents the seal trigger from running. A projection failure after the seal rolls back the full operation. The customer lock does not by itself protect the shared cash row. Projection row locks and database arithmetic handle that shared state.
5. The [balance controller](../../src/main/kotlin/com/finops/ledger/internal/AccountBalanceController.kt) receives the customer JWT after Spring Security verifies it and checks the scope. [LedgerBalanceQuery](../../src/main/kotlin/com/finops/ledger/internal/LedgerBalanceQuery.kt) uses [AccountOwnership](../../src/main/kotlin/com/finops/account/AccountOwnership.kt) and an indexed ledger projection read in one repeatable-read snapshot. Money emits fixed-scale strings. A verified unfunded account gets zero. A missing projection for an existing liability produces a generic integrity error. Non-owners and missing accounts share a 404.

```mermaid
flowchart LR
    A["Lock Account and claim reference"] --> B["Write and validate postings"]
    B --> C["Seal and lock projections by UUID"]
    C --> D["Apply wide deltas and check bounds"]
    D --> E["Commit together"]
    D -->|Failure| F["Roll back all writes"]
```

```mermaid
flowchart LR
    A["Customer JWT"] --> B["Verify Account ownership"]
    B --> C["Read liability and booked projection"]
    C --> D["Format booked and derive available"]
```

## Initialization and reconstruction

V4 locks the journal and ledger tables before rebuilding every ledger-account total from sealed history. An out-of-range or prohibited negative total aborts migration and preserves history. The runtime lacks projection mutation grants. Maintenance uses migration-owner access. See the [runtime grants](../../scripts/grant-ledger-runtime.sql).

- **Verify** using `psql -v ON_ERROR_STOP=1 -f scripts/verify-ledger-balances.sql` as the migration owner. An empty result means stored amounts matched the independently derived totals in that statement's snapshot. A NULL stored amount identifies a missing projection.
- **Reconstruct** from immutable sealed postings and account classifications. Direct sums use wide arithmetic before checking Money bounds.
- **Repair** using `psql -v ON_ERROR_STOP=1 -f scripts/rebuild-ledger-balances.sql` as the migration owner. Pause and drain financial writers first. The script acquires table locks before reading. It has a five-second timeout per lock and a single atomic upsert. Review verification output before and after repair. Re-running on consistent rows preserves timestamps.

```mermaid
flowchart TD
    A["Aggregate sealed history"] --> B["Report missing rows and drift"]
    C["Pause writers and acquire table locks"] --> D["Recompute and validate from sealed history"]
    D --> E["Repair changed rows and commit"]
    D -->|Invalid totals| F["Roll back repair"]
```

Current booked balance reflects all committed, sealed postings. An effective-time historical balance filters by the economic event time. A recorded-time historical balance filters by when FinOps recorded the event. Backdated entries can change effective-time history. No historical API or daily snapshots are introduced.

## Query performance

Measured storage paths using `EXPLAIN (ANALYZE, BUFFERS)` on disposable PostgreSQL 17.12 ARM64 under OrbStack. The synthetic dataset contained 222,200 posting lines across 1,101 journals. Three customer liabilities held 100, 10,000, and 100,000 postings respectively, with corresponding cash debits. Setup committed in one transaction. Tables were analyzed and query inputs warmed. JIT was off. Each value is one observed execution, excluding HTTP and ownership checks.

| Customer postings | Direct aggregation | Projection lookup | Execution shared hits |
| ---: | ---: | ---: | ---: |
| 100 | 0.168 ms | 0.020 ms | 36 / 4 |
| 10,000 | 2.140 ms | 0.015 ms | 245 / 5 |
| 100,000 | 17.301 ms | 0.033 ms | 2,393 / 20 |

Aggregation used the history index for the small account, a bitmap history scan for 10,000 rows, and a parallel sequential posting scan for the largest account. The projection joined through the unique customer association and used its primary key. Repeated updates during fixture setup left multiple projection tuple versions, so buffer hits varied across the three lookups. The experiment demonstrates read amplification in this dataset. It provides no production latency or throughput guarantee. Synchronous writes increase row updates and contention on shared cash. Async projections and materialized views would introduce freshness and recovery trade-offs. [Projection ADR](../adr/0008-ledger-balance-projection.md)

## Tests

[Balance projection tests](../../src/test/kotlin/com/finops/ledger/internal/BalanceProjectionIntegrationTest.kt) cover replay, concurrent credits, projection failure, drift, repair locking, and generated accepted operations. [Migration tests](../../src/test/kotlin/com/finops/ledger/internal/BalanceMigrationIntegrationTest.kt) start from V3 with existing history and exercise V4 backfill and failure. [Account HTTP tests](../../src/test/kotlin/com/finops/account/internal/AccountApiIntegrationTest.kt) cover authorization and missing projections. The [ledger database tests](../../src/test/kotlin/com/finops/ledger/internal/LedgerDatabaseIntegrationTest.kt) cover wide balances, zero net movement, overdraft, and limited database privileges.

## Hands-on exercises

Use an isolated database or disposable integration tests. Keep experiments separate from persisted development data.

### 1. Ledger aggregation

- **Objective:** Reconstruct booked balance using sealed history.
- **Files:** [V4 migration](../../src/main/resources/db/migration/V4__project_ledger_balances.sql).
- **Instructions:** Fund an account in a disposable test, write your own normal-side aggregation, then compare it with the projection.
- **Expected observations:** Both amounts match even though the queries access different rows.
- **Investigate:** How should an empty account and a missing projection differ?

### 2. Query performance

- **Objective:** Explain read amplification from PostgreSQL plans.
- **Files:** [V4](../../src/main/resources/db/migration/V4__project_ledger_balances.sql), [ledger history schema](../../src/main/resources/db/migration/V3__create_double_entry_ledger.sql).
- **Instructions:** Create small and large synthetic histories using balanced staged lines and seals. Compare `EXPLAIN (ANALYZE, BUFFERS)` for aggregation and projection lookup.
- **Expected observations:** The planner may change its scan type as the target account's share of postings grows.
- **Investigate:** Which costs depend on history size, cache state, write churn, or selectivity?

### 3. Lost update

- **Objective:** Reproduce lost updates in an isolated example.
- **Files:** [Projection integration tests](../../src/test/kotlin/com/finops/ledger/internal/BalanceProjectionIntegrationTest.kt).
- **Instructions:** Use two transactions and a barrier on a scratch table. Compare reading a value and writing an application-calculated absolute amount with atomic SQL arithmetic.
- **Expected observations:** Two committed writes can produce different totals depending on the update strategy.
- **Investigate:** Which row version does an atomic update see after waiting at Read Committed?

### 4. Transaction rollback

- **Objective:** Observe journal and projection rollback together.
- **Files:** [Projection integration tests](../../src/test/kotlin/com/finops/ledger/internal/BalanceProjectionIntegrationTest.kt).
- **Instructions:** Run `./gradlew test --tests '*BalanceProjectionIntegrationTest'`. Move the injected fault to a different projection row in a scratch experiment.
- **Expected observations:** Committed state stays consistent even if the fault occurs after another projection was updated.
- **Investigate:** Which component owns the JDBC transaction? How can an enclosing test transaction hide a bug?

### 5. Projection drift

- **Objective:** Distinguish verification, reconstruction, and repair.
- **Files:** [Verification script](../../scripts/verify-ledger-balances.sql), [rebuild script](../../scripts/rebuild-ledger-balances.sql).
- **Instructions:** As the owner of disposable test data, change a projection and delete another. Run verification, repair, and verification again.
- **Expected observations:** Verification reports both differences. A second repair should leave the timestamps unchanged.
- **Investigate:** Why can the migration owner introduce drift? Which grants block the runtime role?

### 6. Concurrent reconstruction

- **Objective:** Reason about a stale read followed by a repair write.
- **Files:** [Rebuild script](../../scripts/rebuild-ledger-balances.sql), [Projection integration tests](../../src/test/kotlin/com/finops/ledger/internal/BalanceProjectionIntegrationTest.kt).
- **Instructions:** Hold a posting transaction open while starting repair. Inspect PostgreSQL blocking and release the writer. Compare the result with a hypothetical repair that reads before locking.
- **Expected observations:** The approved script waits before taking its reconstruction snapshot.
- **Investigate:** What would repeatable-read do if its snapshot were established before waiting for a lock?

### 7. Future reservations

- **Objective:** Explain how holds affect available funds.
- **Files:** [AccountBalance.kt](../../src/main/kotlin/com/finops/ledger/AccountBalance.kt).
- **Instructions:** For EUR 100 booked and EUR 30 held, sketch changes on authorization, release, and settlement. Keep the exercise on paper.
- **Expected observations:** A reservation changes available funds. Settlement makes a financial posting under separate rules.
- **Investigate:** When should the hold disappear relative to the settlement journal? Why should available have no independent setter?

## Knowledge check

1. What distinguishes booked balance from available balance?
2. Which events change reserved, available, and booked funds?
3. Why is the ledger authoritative when the projection is transactional?
4. Which guarantees belong to immutable history and which belong to derived state?
5. What can an asynchronous projection show after an accepted write?
6. How do materialized views differ from a maintained projection table?
7. Where do readers and writers observe strong consistency here?
8. How do index filtering and historical growth affect read amplification?
9. Which extra writes and locks does the projection introduce?
10. How does an unsafe read-modify-write lose a credit?
11. How does an atomic PostgreSQL update avoid stale assignments?
12. Why acquire projection row locks in a deterministic order?
13. What remains committed if the second projection update fails?
14. How can an independent reconstruction expose projection drift?
15. How does the repair lock protocol avoid overwriting newer writes?

## Limitations and learning status

Funding remains synthetic and EUR-only. Projection repair requires an operational writer pause. The shared cash projection has the same representable range as Money and can become a write hot spot. Reservations, historical balance queries, transfers, comprehensive reconciliation, and production performance analysis remain future phases. Learning completion awaits evidence from the exercises or knowledge check.
