# ADR 0007 — Ledger accounting and posting

Status: Accepted after explicit Phase 3.2 design approval.

## Accounting and chart

FinOps keeps books from the institution's perspective. Assets are resources and have a normal debit balance. Liabilities are obligations and have a normal credit balance. Equity is assets less liabilities. Revenue increases equity and expenses reduce it. Phase 3.2 implements asset and liability classifications. The chart contains one system-owned EUR asset, `SIM_CASH_EUR`, provisioned by Flyway. Customer deposit liabilities are instances of the customer-deposit purpose, with codes derived from the customer account UUID. A funding transaction lazily creates the single liability account for an existing active customer account. This avoids change to Account creation and permits existing accounts to follow the same path.

| Event | Debit | Credit | Institution effect |
| --- | --- | --- | --- |
| Fund EUR 100 | Simulated cash 100 | Customer liability 100 | Assets and liabilities both rise by 100. |
| Transfer EUR 30 from A to B | A liability 30 | B liability 30 | The liability moves between customers. Total liabilities stay constant. |
| Withdraw EUR 20 | Customer liability 20 | Simulated cash 20 | Assets and liabilities both fall by 20. |
| Invalid event | Simulated cash 100 | Customer liability 90 | Reject the entry. |
| Split funding EUR 100 | Simulated cash 100 | A liability 70 and B liability 30 | Valid when the accounts and currency match. |

The supported funding command targets one account. The domain can represent multi-line movements. Transfer and withdrawal orchestration, real settlement, customer-visible balances, and reversals belong to later phases.

## Persistence and financial invariants

[V3](../../src/main/resources/db/migration/V3__create_double_entry_ledger.sql) creates `ledger_account`, `journal_entry`, and `ledger_posting`. Composite foreign keys guarantee that posting, journal, ledger account, and any associated customer account agree on currency. The FK into Account depends only on the customer account key and currency. Account still owns all customer writes. Row checks enforce classifications, purposes, supported currencies, line numbers, sides, and positive BIGINT minor units. Codes and customer associations are unique. System purpose is unique per currency. The journal operation key is unique across source and business reference. Deterministic lines use `(journal_entry_id, line_number)` as their identity. Repeated account references are valid. Funding sets effective and recorded instants together at microsecond precision. Source and reference identify the event. Free-form descriptions and backdating are outside the current command.

Kotlin uses immutable journal data and sums positive posting magnitudes in BigInteger. PostgreSQL independently computes exact totals on seal using the wide result of `SUM(bigint)`. Both sides must be present and equal. The only persisted source in this phase is simulated funding. At seal, debits must reference simulated cash and credits must reference customer-deposit liabilities. Phase 3.2 has one production chart currency. Domain and schema currency constraints still recognize the approved Money denominations where applicable.

The seal flag is a transaction-local assembly mechanism. PostgreSQL requires insertions to start unsealed. It checks the complete entry and only permits updating a header to seal it. The deferred constraint checks its final state before commit. Posting inserts lock their parent and reject appends after sealing. A competing transaction cannot attach a line to an uncommitted journal. Update, delete, and truncate guards protect postings. The customer association, ledger metadata, and sealed header are also protected. Corrections must append a new compensating entry when reversals are introduced. [PostgreSQL constraints](https://www.postgresql.org/docs/17/ddl-constraints.html) · [Constraint triggers](https://www.postgresql.org/docs/17/sql-createtrigger.html)

## Transaction and duplicate handling

The Spring-managed funding entry point starts a Read Committed transaction or joins an existing transaction. Account's eligibility method requires that transaction and locks the same customer row as lifecycle changes. It returns an eligibility and currency snapshot while holding the lock until transaction end. jOOQ executes through Spring's transaction-bound connection. The service validates eligibility before creating a journal, claims a stable caller-supplied UUID using the unique database key, resolves the chart and liability, inserts the validated lines, and seals the journal. Duplicate claims return without provisioning. Persistence and validation exceptions abort the operation. Programming errors and database failures remain exceptions. No external I/O occurs while locks are held. [Spring transaction propagation](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/tx-propagation.html) · [PostgreSQL row locks](https://www.postgresql.org/docs/17/explicit-locking.html)

The source and UUID protect financial effects across customers and amounts. A caller that wants the same logical operation retried must reuse its UUID. Duplicate detection does not provide API response replay, payload fingerprinting, or event deduplication. No retry loop is needed for Phase 3.2. The database rolls back a failed transaction. Future multi-account operations need deterministic locking, and any transient retry must start a fresh transaction.

## Access and alternatives

Trusted application code can fund a customer or query posted journals and ordered account history. Customers have no funding or generic journal posting route. The [runtime grants](../../scripts/grant-ledger-runtime.sql) expect a dedicated non-owning role with no inherited write or DDL rights. Apply with the migration owner after V4 using `psql -v runtime_role=your_role -f scripts/grant-ledger-runtime.sql`. Configure Flyway with migration credentials and the application DataSource with runtime credentials. The local convenience setup shares migration and application credentials. Its ordinary SQL runs through the triggers, while privileged owners and superusers can alter or disable protection. Raw runtime SQL with allowed grants is trusted and still faces accounting constraints. The Kotlin funding command supplies customer lifecycle eligibility and limits commands to a single target. An operational operator identity and audit policy remain open.

An application-only check leaves direct SQL outside the balancing guarantee. A restricted stored procedure can centralize writes but adds routine-level privileges and embeds more orchestration in database code. The seal approach preserves explicit jOOQ writes while enforcing committed integrity independently. Eager customer-linked provisioning would couple Account creation to Ledger or require lifecycle events. Lazy provisioning supports current and existing customers with one dependency direction.

Phase 3.3 attaches a synchronous balance update to the existing seal and adds owner-only balance reads. See [ADR 0008](0008-ledger-balance-projection.md).

## Internal transfer source

Phase 3.4 adds an internal transfer source. It carries the transfer UUID as its journal business reference. Only one debit and one credit on distinct customer deposit liabilities can seal. V5 checks debit, credit, owner, currency, and journal linkage against the Transfer record. See [ADR 0009](0009-internal-transfer-transaction.md).
