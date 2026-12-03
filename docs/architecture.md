# Architecture

Use one Gradle application module on Java 21, rooted at `com.finops`. Introduce packages as capabilities arrive. Each business package exposes an explicit API and owns its tables and write paths. Use subpackages for implementation when useful. Verify allowed dependencies and cycles with Spring Modulith. Kotlin `internal` limits compilation-module visibility and offers no package isolation. See [ADR 0001](adr/0001-modular-monolith.md).

## Module ownership and allowed directions

| Module | Owns | Allowed business dependencies |
| --- | --- | --- |
| account | Owner, currency, lifecycle, eligibility | shared |
| ledger | Ledger accounts, journal, postings, balance projections, reservations | account, shared |
| transfer | Transfer state, history, orchestration, request idempotency from 3.6 | account, ledger, shared, outbox from 4.1, risk from 6.2 if applied |
| payment | Payment state, provider adapter, recovery, provider idempotency | account, ledger, outbox, risk from 6.2 |
| outbox | Durable event records, claims, retry metadata, Kafka publisher | shared |
| reconciliation | Provider/internal comparisons, reports, run history | payment, ledger |
| risk | Limits and simulated risk results | account, shared |
| notification | Consumed event identities and simulated delivery | event contracts through explicit named interfaces |
| shared | Money, currency, and narrowly shared value or event contracts | None |
| config | Framework wiring | Business modules as needed for wiring |

Additional modules can use shared value types where necessary. Module callers use public commands, queries, or versioned events. Each module controls access to its repositories. Keep adapters behind module boundaries and add interfaces where a genuine boundary needs them.

## Write and recovery paths

- Transfers use a synchronous orchestration transaction. Validate eligibility under the chosen transaction protocol, lock balance rows in a deterministic order, write balanced postings and projections, and commit the transfer state. Phase 3.6 adds the idempotency result. Starting in 4.1, append the outbox record in the same commit.
- Keep the transaction on an intercepted Spring entry point or use an explicit transaction template. Verify jOOQ uses the same transaction-bound connection. Business rejections must occur before financial mutations or use a boundary that rolls back those mutations. Name the rollback policy and test it.
- Publish outbox claims through short database transactions. Call Kafka outside those transactions. Mark a publication complete only after broker acknowledgment. Expired claims recover after crashes and can redeliver the same event ID.
- Payments persist intent and reservation changes in short transactions. Call the provider outside the transaction. Apply a confirmed outcome in another transaction with guarded transitions and unique financial effect identities. Query provider status or reconcile ambiguous outcomes.
- Store journal and projections in PostgreSQL. Rebuild projections from journal records and active reservations. Reconciliation reads through module APIs and writes findings for review.

## Dependency introduction

Phase 1 establishes Kotlin/JVM, Java 21, Gradle Wrapper and Kotlin DSL, Version Catalog, Spring Boot MVC, Jackson Kotlin, Actuator, HikariCP, PostgreSQL, Flyway, jOOQ, JUnit 5, Testcontainers, Spring Modulith, ktlint, Detekt, EditorConfig, Compose, and GitHub Actions. Verify stable version compatibility and reproducible code generation before pinning versions. Phase 2 adds API security and OpenAPI. Phase 3 adds property testing. Phase 4 adds Kafka, Phase 5 introduces coroutine dependencies if justified by provider I/O, and Phase 7 adds the observability and profiling tools. Use test doubles where they serve the test and keep infrastructure behavior in integration tests.

See [ADR 0003](adr/0003-transaction-and-delivery-boundaries.md) for the transaction and recovery trade-offs.

## Phase 1 runtime and build

The `com.finops` application starts Spring MVC and exposes Actuator health. Readiness includes database connectivity. Liveness observes application state. Runtime HikariCP, Flyway, and jOOQ are wired by Spring Boot using the configured PostgreSQL DataSource. Flyway initializes the `finops` schema and records versioned migration history.

The Gradle build generates Java from the same Flyway migrations on a disposable PostgreSQL instance. The generated namespace `com.finopsdb.jooq` sits outside the application module package root. The architecture test runs `ApplicationModules.verify()` against that root. Business packages and their allowed dependencies enter with their features. See [ADR 0004](adr/0004-foundation-build-and-schema-generation.md).

## Phase 2 account module

The account module owns `finops.account`, customer ownership, EUR currency, lifecycle, and a point-in-time eligibility query. The root package exposes typed IDs and `AccountEligibility.isEligible`. HTTP DTOs, domain mutation, and jOOQ access stay in the module's `internal` subpackage. Spring Security wiring stays in `config`. Modulith detects the account module and verifies cross-module dependencies and access to internals.

Customers open pending accounts and read their own rows. Operators activate, block, and unblock accounts through the admin scope. State changes lock one account row and validate the committed state before updating it. Eligibility is a snapshot for callers. Financial writes must recheck account state under the transaction protocol designed for that operation. See [ADR 0005](adr/0005-account-lifecycle-and-access.md) and the [OpenAPI contract](api/accounts.openapi.yml).

## Phase 3.1 shared monetary model

The shared module exposes `Money` and `Currency` from its root package. The core types have no Spring, Jackson, or persistence dependencies. A module-internal Jackson adapter implements the fixed-scale decimal string contract. Account depends on the shared currency enum and enforces EUR as an account rule. Future persistence maps checked minor units and an explicit currency code. See [ADR 0006](adr/0006-money-representation.md).

## Phase 3.2 ledger module

Ledger owns the cash asset, customer deposit liabilities, and immutable posting history. Its public API provides trusted synthetic EUR funding and read-only journal and account history queries. Ledger depends on the public Account eligibility API and Shared Money types. An Account row lock protects funding eligibility through commit. A composite database foreign key connects a liability to its customer account and currency. Account owns customer status and remains independent of Ledger.

A Spring transaction claims the reference, provisions any liability, and assembles and seals the complete journal. PostgreSQL independently protects currency compatibility, positive lines, equal totals, and immutability. Derived totals and customer availability remain separate concerns. See [ADR 0007](adr/0007-ledger-accounting-and-posting.md).

## Phase 3.3 ledger balance projection

PostgreSQL maintains one booked balance per ledger account. V4 backfills existing accounts from sealed history and provisions zero rows for new ledger accounts. Sealing updates projections in the journal transaction using wide deltas and ordered row locks. Ledger retains ownership of postings and projection writes. Account exposes an owner-and-currency query to Ledger, preserving the existing dependency direction. The owner-only endpoint derives availability from booked because holds are absent. Privileged maintenance verifies or rebuilds projections against authoritative postings. See [ADR 0008](adr/0008-ledger-balance-projection.md).


## Phase 3.4 transfer module

Transfer owns immutable completed records and authorized reads. The application service opens one Read Committed transaction through a template. Account locks both customer rows in PostgreSQL UUID order and exposes their owner, currency, and eligibility. Ledger obtains both liability balance locks in ledger UUID order and checks funds and overflow before sealing the debit and credit. The previous projection trigger handles both sides of the booked change. Deferred constraints link each transfer to its exact sealed journal at commit.

Transfer uses the Account and Ledger public APIs. Account remains independent of both financial modules. The database link checks ensure that ordinary SQL writers cannot commit an orphan or a mismatched journal. The actor-scoped business reference protects one financial effect. The test-only HTTP adapter enforces ownership of the source and redacts counterparty fields in history. See [ADR 0009](adr/0009-internal-transfer-transaction.md) and the [OpenAPI contract](api/transfers.openapi.yml).


## Phase 3.5 transfer retry

Transfer retains the Account-then-Ledger lock protocol. Each attempt owns a Read Committed transaction. The application considers a new attempt after a confirmed PostgreSQL deadlock or serialization abort only when Spring has completed rollback and released the transaction-bound JDBC resources. The three-attempt limit preserves the actor and business reference and reruns the current eligibility and funds checks. See [ADR 0010](adr/0010-postgresql-transfer-concurrency.md).

## Phase 3.6 transfer idempotency

Transfer stores the customer-scoped key, versioned fingerprint, and original response on the immutable transfer row. Replay shares the transaction and ownership boundary and performs no additional posting. Rejected transfers leave the key available. Transfer routes default to denied outside the test profile and can be activated in verified environments with `finops.transfers.enabled`. See [ADR 0011](adr/0011-transfer-idempotent-replay.md).

## Phase 4.1 transactional outbox

Transfer writes its completion event through the Outbox append API in the existing financial transaction. Reciprocal PostgreSQL constraints enforce one matching event on every new transfer. Outbox owns event persistence and the guarded claim and acknowledgment operations. These operations commit in independent, short Read Committed transactions, leaving delivery outside the database transaction. Phase 4.1 uses explicit PostgreSQL test workers. See [ADR 0013](adr/0013-transactional-outbox.md) and the [cutover plan](phases/4.1.md#cutover).
