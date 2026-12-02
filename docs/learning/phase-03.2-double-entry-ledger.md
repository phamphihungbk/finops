# Phase 3.2 — Double-entry ledger

## Learning objectives

Trace a simulated funding command from Account eligibility through a Spring transaction and PostgreSQL commit. Explain account classification and the institutional accounting equation. Defend domain, transaction, and database guarantees separately. Use jOOQ and real PostgreSQL to verify rollback, immutability, and concurrency.

## Accounting and module model

FinOps books record assets and liabilities. Debit increases an asset, and credit increases a liability. Debit decreases a liability, and credit decreases an asset. Equity is the residual. Revenue and expenses change equity. Phase 3.2 needs an asset for simulated cash and a liability for each funded customer. See the [chart and worked examples](../adr/0007-ledger-accounting-and-posting.md#accounting-and-chart).

A customer account represents identity and lifecycle. A ledger account classifies postings on FinOps' books. The chart defines account purposes such as simulated cash and customer deposits. The ledger instantiates one deposit liability per funded customer account. This allows existing customer accounts to be funded through the same command as new ones.

```mermaid
erDiagram
    ACCOUNT o|--o| LEDGER_ACCOUNT : links
    JOURNAL_ENTRY ||--|{ LEDGER_POSTING : contains
    LEDGER_ACCOUNT ||--o{ LEDGER_POSTING : receives
    ACCOUNT {
        uuid id PK
        string currency
    }
    LEDGER_ACCOUNT {
        uuid id PK
        string code UK
        string classification
        string purpose
        string currency
        uuid customer_account_id FK
        timestamptz created_at
    }
    JOURNAL_ENTRY {
        uuid id PK
        string source_type
        uuid business_reference
        string currency
        timestamptz effective_at
        timestamptz recorded_at
        boolean sealed
    }
    LEDGER_POSTING {
        uuid journal_entry_id PK, FK
        int line_number PK
        uuid ledger_account_id FK
        string currency
        string direction
        bigint amount_minor
    }
```

[Ledger account types](../../src/main/kotlin/com/finops/ledger/internal/LedgerAccount.kt) derive classification and normal side from purpose. Typed identifiers distinguish a ledger account ID, journal ID, and customer account ID at Kotlin call sites. JVM value-class APIs can lower to UUID and box at generic or nullable boundaries. [JournalEntry](../../src/main/kotlin/com/finops/ledger/JournalEntry.kt) has a private constructor and snapshots its postings in an unmodifiable list. A posting's data-class copy still reruns positive amount and line-number validation. Journal validation rejects duplicate line numbers, missing sides, unequal totals, and currency disagreement. BigInteger sums preserve exactness for valid multi-line totals wider than a Long.

## Funding walkthrough

1. **Enter the transaction.** A trusted caller invokes [LedgerService.fund](../../src/main/kotlin/com/finops/ledger/LedgerService.kt) through its Spring proxy. The entry point starts a Read Committed transaction or joins an existing one. The private helper participates in that existing boundary. Its behavior does not depend on self-invocation activating another proxy.
2. **Check eligibility under lock.** [AccountEligibility](../../src/main/kotlin/com/finops/account/AccountEligibility.kt) requires the existing transaction. It locks the customer row before reading status and currency. Blocking and funding therefore serialize over the same row. The command returns a typed result for invalid amount, missing or inactive account, or currency mismatch before writing.
3. **Claim reference and resolve the chart.** The [jOOQ repository](../../src/main/kotlin/com/finops/ledger/internal/PostgresLedgerRepository.kt) inserts the unsealed header against the unique source and reference key. A duplicate returns before provisioning. The repository reads the seeded cash account and inserts or reuses the unique customer deposit liability. No arbitrary opening balance is assigned.
4. **Create and write the balanced journal.** The service gives the journal one cash debit and one liability credit of equal positive Money. The domain validates before posting insertions. jOOQ binds Java UUIDs, currency codes, offset date-times, and long minor units on the connection managed by Spring. Constraints enforce line identity, positive amount, and matching currencies. The seal checks both totals and the funding account roles.
5. **Commit or roll back.** PostgreSQL checks the final sealed state through a deferred constraint trigger. A failed line, seal, or commit prevents a journal, partial lines, and newly provisioned liability from surviving. The service result reaches the caller after the interceptor commits when the service owns the transaction. A caller-owned transaction still needs to commit. A duplicate is a normal return because it performs no financial write. jOOQ exceptions propagate for rollback.

### Enforcement boundaries

| Layer | Guarantee |
| --- | --- |
| Kotlin | Valid value shapes, positive posting amounts, immutable collection, and exact same-currency aggregate balance. |
| Spring transaction | Eligibility lock, duplicate claim, provisioning, and header and posting writes share one commit. No external I/O occurs while locks are held. |
| PostgreSQL | Referential and currency consistency, unique operation and account keys, source-specific legs, exact balance at seal, no unsealed commit, and ordinary DML guards on historical rows. |
| Application access and deployment | Customers have no funding or generic journal endpoint. The dedicated runtime role has only required grants when deployed separately. Migration owners and superusers retain administrative power. |

A regular CHECK constraint sees one row. The database uses triggers for totals and final-state validation. Posting insertion and sealing both acquire the parent row lock. Read operations only return sealed journals. The API returns domain values and history line views, preserving generated database records inside Ledger. Spring Modulith checks that Ledger depends on Account's public API and Shared. [V3 migration](../../src/main/resources/db/migration/V3__create_double_entry_ledger.sql) · [Runtime grants](../../scripts/grant-ledger-runtime.sql)

A journal describes an event. A posting is one account movement within that event. Derived accounting balances aggregate normal-side differences. Booked customer balances require a defined relationship to the liability and posted history. Available balances additionally account for policy and reservations. Phase 3.3 maintains a synchronous booked projection and derives available until holds exist. See the [balance management guide](phase-03.3-balance-management.md).

## Testing

[Domain tests](../../src/test/kotlin/com/finops/ledger/JournalEntryTest.kt) cover classification effects through worked movements, structural rules, wide totals, and collection immutability. [Kotest properties](../../src/test/kotlin/com/finops/ledger/JournalPropertyTest.kt) generate funding splits and perturb them to test rejection. [Funding integration tests](../../src/test/kotlin/com/finops/ledger/internal/LedgerFundingIntegrationTest.kt) cover history, duplicate calls, provisioning, lifecycle races, and second-line fault injection through the real Spring proxy. [Database integration tests](../../src/test/kotlin/com/finops/ledger/internal/LedgerDatabaseIntegrationTest.kt) check direct SQL, visibility, wide totals, and limited-role privileges. Account HTTP tests confirm funding and generic posting routes are unavailable to customers.

## Hands-on exercises

Use the disposable Testcontainers database or an isolated scratch branch. Keep experiments separate from persisted development data.

### 1. Accounting reasoning

- **Objective:** Translate three economic events into institutional debits and credits.
- **Files:** [LedgerAccount.kt](../../src/main/kotlin/com/finops/ledger/internal/LedgerAccount.kt), [JournalEntry.kt](../../src/main/kotlin/com/finops/ledger/JournalEntry.kt).
- **Instructions:** Before looking at the worked example tests, write the lines for funding, a customer-to-customer transfer, and a withdrawal. Replay each on paper from the institution's view.
- **Expected observations:** Both sides balance in each event. The normal side determines whether the account's derived balance rises or falls.
- **Investigate:** What changes in assets and liabilities? Why can a customer see their bank balance as an asset?

### 2. Financial invariant enforcement

- **Objective:** Identify separate enforcement of journal totals in Kotlin and PostgreSQL.
- **Files:** [JournalEntry.kt](../../src/main/kotlin/com/finops/ledger/JournalEntry.kt), [V3](../../src/main/resources/db/migration/V3__create_double_entry_ledger.sql).
- **Instructions:** Create an unbalanced sample in a scratch unit test. Then stage equivalent lines through raw SQL in a PostgreSQL test and attempt to seal them.
- **Expected observations:** The two write paths reject the same event at different stages.
- **Investigate:** Which invalid states can the aggregate detect without fetching an account? Which need database constraints?

### 3. Transaction rollback

- **Objective:** Observe committed state after a failure during posting.
- **Files:** [LedgerService.kt](../../src/main/kotlin/com/finops/ledger/LedgerService.kt), [Funding integration tests](../../src/test/kotlin/com/finops/ledger/internal/LedgerFundingIntegrationTest.kt).
- **Instructions:** Run `./gradlew test --tests '*LedgerFundingIntegrationTest'`. Read the fault-injection test and try a separate failure at sealing on a scratch branch.
- **Expected observations:** The command fails and the next transaction sees neither a header nor a partial posting.
- **Investigate:** Why would an enclosing rollback-only test transaction be weaker evidence?

### 4. Database constraints

- **Objective:** Separate per-row, referential, and cross-row enforcement.
- **Files:** [V3](../../src/main/resources/db/migration/V3__create_double_entry_ledger.sql), [Database integration tests](../../src/test/kotlin/com/finops/ledger/internal/LedgerDatabaseIntegrationTest.kt).
- **Instructions:** Run `./gradlew test --tests '*LedgerDatabaseIntegrationTest'`. Add one raw insert with a wrong currency and one valid insert that leaves a journal unsealed.
- **Expected observations:** Some statements fail immediately. An unsealed journal can fail when its transaction tries to commit.
- **Investigate:** What evidence would distinguish a role denial from a trigger rejection?

### 5. Duplicate financial operations

- **Objective:** Observe one committed effect during concurrent duplicate funding.
- **Files:** [PostgresLedgerRepository.kt](../../src/main/kotlin/com/finops/ledger/internal/PostgresLedgerRepository.kt), [Funding integration tests](../../src/test/kotlin/com/finops/ledger/internal/LedgerFundingIntegrationTest.kt).
- **Instructions:** Run the concurrent duplicate test. Compare same and different references for the same account. Inspect committed header and account counts.
- **Expected observations:** One shared reference produces one journal. Distinct references can produce two journals using one liability.
- **Investigate:** How does the unique index coordinate callers? What extra information would response replay require?

### 6. Ledger reconstruction

- **Objective:** Reconstruct accounting totals from append-only rows.
- **Files:** [V3](../../src/main/resources/db/migration/V3__create_double_entry_ledger.sql), [Accounting ADR](../adr/0007-ledger-accounting-and-posting.md).
- **Instructions:** Write a scratch SQL query over sealed postings grouped by ledger account. Produce a debit total, credit total, and normal-side difference. Try it on a few funded test accounts.
- **Expected observations:** Cash and deposit liabilities use opposite normal sides. Aggregate results can be wider than individual amounts.
- **Investigate:** Which additional facts would a booked or available balance query require?

### 7. Spring transaction proxies

- **Objective:** Observe the difference between intercepted calls and self-invocation.
- **Files:** [LedgerService.kt](../../src/main/kotlin/com/finops/ledger/LedgerService.kt), [AccountEligibility.kt](../../src/main/kotlin/com/finops/account/AccountEligibility.kt).
- **Instructions:** In an isolated test bean, compare an annotated method called by another bean with an invocation from the same bean. Inspect active transaction state and attempt a call to the transaction-required eligibility API.
- **Expected observations:** The proxy decides whether the annotated boundary runs. The eligibility method rejects an invocation without a transaction.
- **Investigate:** How would an explicit transaction template change the behavior? Why does the funding private helper work?

## Knowledge check

1. How does a funding event change assets, liabilities, and equity?
2. Why is a customer deposit a liability in this ledger?
3. Why do debits affect assets and liabilities differently?
4. Which responsibilities belong to customer accounts and which belong to ledger accounts?
5. What does a journal entry represent that a single posting cannot?
6. Which database and permission mechanisms make posted history append-only?
7. How do you establish an opening balance through simulated cash without assigning a balance field?
8. Why do equal currency and balanced postings require different enforcement mechanisms?
9. Why cannot a normal PostgreSQL CHECK compare journal totals? How does the deferred seal check help?
10. Where does the Spring transaction begin and end when the caller already has an active transaction?
11. Which propagation behavior protects Account eligibility and why?
12. What remains committed when the second posting insert fails?
13. How does jOOQ participate in Spring's transaction-bound JDBC connection?
14. What does a unique operation reference guarantee under concurrency? What would full request idempotency add?
15. How would you derive a ledger-account balance from postings? What further rules define customer availability?

## Limitations and learning status

Funding uses synthetic EUR and trusted application callers. The deployed grants require a separately provisioned non-owning role. Operational actor auditing, financial corrections, operation limits, non-EUR chart provisioning, multi-account lock ordering, and customer balance policies remain future work. Learner completion awaits evidence from the exercises or knowledge check.
