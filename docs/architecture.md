# Architecture

Use one Gradle application module on Java 21, rooted at `com.finops`. Introduce packages as capabilities arrive. Each business package exposes an explicit API and owns its tables and write paths. Use subpackages for implementation when useful. Verify allowed dependencies and cycles with Spring Modulith. Kotlin `internal` limits compilation-module visibility and offers no package isolation. See [ADR 0001](adr/0001-modular-monolith.md).

## System context

This view covers the implementation through Phase 6.3. API clients use one Spring Boot deployment backed by PostgreSQL.

```mermaid
flowchart LR
    Client["API clients"]
    Issuer["Configured JWT issuer"]
    App["FinOps Spring Boot application"]
    DB[("PostgreSQL / financial, consumer, notification, reconciliation, and risk schemas")]
    Broker["Kafka / transfer events topic"]
    Operator["Internal recovery CLI"]
    Simulator["Separate payment simulator"]
    PaymentDiagnostics["Authorized payment diagnostics"]
    Reconcile["Internal reconciliation CLI"]
    RiskSimulator["Separate risk simulator"]
    RiskAdmin["Risk policy, key, and cutover administrators"]
    Client -->|HTTP API and bearer token| App
    Operator -->|Guarded replay, release, and diagnostics| DB
    Operator -->|Read-only offset diagnostics| Broker
    PaymentDiagnostics -->|Restricted recovery view| DB
    Reconcile -->|Role-scoped capture and operator commands| DB
    Reconcile -->|Export-only authenticated HTTP| Simulator
    Reconcile -.->|Trusted verifier checks original pin when needed| Simulator
    App -->|Issuer metadata and verification keys| Issuer
    App -->|Financial JDBC and two restricted consumer pools| DB
    App -->|Publisher identity, when enabled| Broker
    Broker -->|Transfer Completion group and identity| App
    Broker -->|Independent Notifications group and identity| App
    App -->|Authenticated provider HTTP, when enabled| Simulator
    App -->|Authenticated decision HTTP outside JDBC| RiskSimulator
    RiskAdmin -->|Separate guarded roles| DB
```

The issuer link applies to environments configured for external JWT validation. Local, test, and Kind profiles use a synthetic token decoder. Customer transfer and admin reversal routes have independent activation flags. Both are enabled in the test profile and require explicit activation in other profiles. Kafka delivery and Notifications each default to off. Their consumers use separate Kafka identities and restricted PostgreSQL pools. Notifications uses guarded operations for all runtime writes. See [Spring configuration](../src/main/resources/application.yml), [security wiring](../src/main/kotlin/com/finops/config/ApiSecurity.kt), and the [Kafka runbook](kafka-runbook.md).

Phase 7.1 adds an optional Kind topology for this application. [Local deployment](#phase-71-local-deployment)

## Module ownership and allowed directions

| Implemented module | Owns | Direct business dependencies |
| --- | --- | --- |
| account | Owner, currency, lifecycle, eligibility | shared |
| ledger | Ledger accounts, journal, postings, booked balance projections, holds, and payment posting operations | account, shared |
| transfer | Transfer and reversal records, history, orchestration, idempotency | account, ledger, outbox, risk, shared |
| outbox | Durable completion events, leases, retries, parking and release, Kafka publication | eventdelivery |
| eventdelivery | Versioned wire codec, shared listener and partition recovery, and delivery metrics | None |
| transfercompletion | Kafka consumer, quarantine, replay, receipts, and completion projection | eventdelivery |
| notification | Immutable simulated notifications, receipts, quarantine, and replay | eventdelivery |
| eventoperator | Internal CLI orchestration and diagnostics | eventdelivery, notification, transfercompletion |
| payment | Immutable outbound intent, reservation lifecycle, release authority, guarded provider evidence, internal submission, settlement, reversal, and durable recovery work | account, ledger, risk, shared |
| reconciliation | Captures, findings, operator decisions, and guarded requeue orchestration | payment, shared |
| risk | Approval verification, policy, daily usage, and immutable charges | shared |
| shared | Exact Money and currency | None |

```mermaid
flowchart LR
    Transfer --> Account
    Transfer --> Ledger
    Transfer --> Outbox
    Transfer --> Risk
    Transfer --> Shared
    Ledger --> Account
    Ledger --> Shared
    Account --> Shared
    Outbox --> EventDelivery
    TransferCompletion --> EventDelivery
    EventOperator --> EventDelivery
    EventOperator --> TransferCompletion
    EventOperator --> Notification
    Notification --> EventDelivery
    Payment --> Account
    Payment --> Ledger
    Payment --> Risk
    Payment --> Shared
    Risk --> Shared
    Reconciliation --> Payment
    Reconciliation --> Shared
```

Arrows point from caller to dependency. Framework wiring in `config` sits outside this business dependency view. Module callers use public commands, queries, or versioned events. Each module controls access to its repositories. See [Modulith checks](../src/test/kotlin/com/finops/ArchitectureTest.kt).

## Write and recovery paths

- Transfers lock Accounts and balance projections in a deterministic order. The transfer, replay binding, sealed journal, postings, balance changes, and completion event commit together. Recoverable database aborts retry after rollback and JDBC cleanup.
- Transfers and reversals own programmatic transaction boundaries. Funding uses an intercepted Spring transaction. jOOQ participates through the transaction-bound connection. Rejections either occur before financial mutations or roll back the attempt.
- Claim and acknowledgment each own a short, committed transaction. When enabled, Kafka publication runs between them. An unpublished event can be reclaimed with the same event ID and a fresh token after both lease expiry and its retry deadline. Each Kafka consumer commits its own effect or matching durable quarantine before its own offset.
- PostgreSQL stores the authoritative journal and its booked balance projection. Privileged maintenance can verify or rebuild projections from sealed postings.
- Payment creation checks owned currency and creates a version-zero intent. Guarded evidence updates compare the provider snapshot to the immutable intent under a Payment row lock. Reserve and cancel coordinate Account, Ledger balance, and Payment locks before changing the hold. New journal debits must leave booked funds covering the remaining active holds.

- New transfers and Payment reservations request signed risk decisions outside JDBC. PostgreSQL verifies the command and commits its charge and shared customer/currency UTC counter with the financial effect. Exact replays reuse the committed result.
- Payment recovery claims separately from financial writes, checks status outside JDBC, and records verified evidence in its own transaction. Local application and work completion share a fenced transaction.

[Business workflows](architecture-workflows.md) trace financial writes, event recovery, and payment recovery. See [ADR 0003](adr/0003-transaction-and-delivery-boundaries.md) and the [roadmap](roadmap.md).

## PostgreSQL relationships

```mermaid
erDiagram
    ACCOUNT |o..o| LEDGER_ACCOUNT : "has customer liability"
    LEDGER_ACCOUNT ||--|| LEDGER_ACCOUNT_BALANCE : "has booked projection"
    JOURNAL_ENTRY ||--|{ LEDGER_POSTING : "contains lines"
    LEDGER_ACCOUNT ||..o{ LEDGER_POSTING : "receives postings"
    ACCOUNT ||..o{ TRANSFER : "is source"
    ACCOUNT ||--o{ PAYMENT : "is payment source"
    PAYMENT {
        uuid id PK
        uuid provider_request_id UK
        uuid source_account_id FK
        bigint amount_minor
        bigint version
        uuid simulator_instance_id
        bigint submission_attempt
        bigint provider_revision
        bigint ambiguous_attempt
    }
    PAYMENT ||--o| PAYMENT_DISPATCH_TIMING : "stamps submission and dispatch"
    RECONCILIATION_RUN ||--o{ RECONCILIATION_PAGE : "checkpoints captured input"
    RECONCILIATION_RUN ||--o{ COVERAGE_GAP : "records unverifiable scope"
    RECONCILIATION_RUN ||--o{ FINDING_TRANSITION : "supplies captured evidence"
    RECONCILIATION_FINDING ||--o{ FINDING_TRANSITION : "retains state history"
    OPERATOR_AUDIT ||--o| RECOVERY_RELEASE : "records accepted requeue"
    PAYMENT_RECOVERY ||--o{ RECOVERY_RELEASE : "retains prior attempts"
    PAYMENT ||--o{ PAYMENT_RECOVERY : "has distinct outcome and reversal work"
    PAYMENT_RECOVERY {
        bigint id PK
        uuid payment_id FK
        text kind
        text state
        integer attempts
        timestamptz dispatch_until
        timestamptz next_eligible_at
        timestamptz lease_until
    }
    PAYMENT ||--o| LEDGER_HOLD : "has durable hold"
    PAYMENT ||--o| PAYMENT_APPLICATION : "records applied outcome"
    JOURNAL_ENTRY |o..o| PAYMENT_APPLICATION : "backs successful outcome"
    PAYMENT ||--o| PAYMENT_REVERSAL_CONFIRMATION : "records pinned evidence"
    PAYMENT_REVERSAL_CONFIRMATION ||--o| PAYMENT_REVERSAL : "authorizes inverse"
    PAYMENT ||--o| PAYMENT_REVERSAL : "has full reversal"
    JOURNAL_ENTRY ||..o| PAYMENT_REVERSAL : "backs inverse"
    LEDGER_ACCOUNT ||--o{ LEDGER_HOLD : "reserves liability"
    JOURNAL_ENTRY |o..o| LEDGER_HOLD : "backs consumption"
    LEDGER_HOLD {
        uuid payment_id PK, FK
        uuid ledger_account_id FK
        uuid consumption_journal_id FK, UK
        bigint amount_minor
        text status
    }
    ACCOUNT ||..o{ TRANSFER : "is destination"
    JOURNAL_ENTRY ||..o| TRANSFER : "backs transfer"
    TRANSFER ||..o| TRANSFER_REVERSAL : "has full reversal"
    JOURNAL_ENTRY ||..o| TRANSFER_REVERSAL : "backs reversal"
    TRANSFER ||..o| RISK_CHARGE : "requires post-cutover transfer charge"
    LEDGER_HOLD ||..o| RISK_CHARGE : "requires post-cutover reservation charge"
    RISK_POLICY_VERSION ||--o{ RISK_CHARGE : "preserves applied caps"
    RISK_POLICY_VERSION ||--o| RISK_POLICY_HEAD : "can be effective for currency"
    RISK_VERIFIER_KEY ||--o{ RISK_CHARGE : "verified approval"
    RISK_DAILY_USAGE ||..o{ RISK_CHARGE : "aggregates by customer currency and UTC day"
    RISK_CHARGE {
        text kind PK
        uuid operation_id PK
        uuid decision_id UK
        uuid customer_id
        text currency
        date budget_day
        timestamptz admitted_at
        bigint amount_minor
        bigint policy_version FK
        uuid key_id FK
    }
    TRANSFER ||..o| OUTBOX_EVENT : "has completion event"
    OUTBOX_EVENT ||--o{ OUTBOX_RELEASE_AUDIT : "records releases"
    QUARANTINE ||--o{ REPLAY_AUDIT : "records attempts"
    QUARANTINE {
        bigint quarantine_id PK
        text cluster_id
        text topic_id
        integer partition_id
        bigint source_offset
    }
    CONSUMER_RECEIPT {
        text consumer_name PK
        uuid event_id PK
    }
    TRANSFER_COMPLETION {
        uuid transfer_id PK
        uuid event_id UK
        timestamptz occurred_at
    }
    NOTIFICATION_RECEIPT ||..|| NOTIFICATION : "commits together through guard"
    NOTIFICATION_QUARANTINE ||--o{ NOTIFICATION_REPLAY_AUDIT : "records attempts"
    NOTIFICATION_RECEIPT {
        text consumer_name PK
        uuid event_id PK
    }
    NOTIFICATION {
        uuid event_id PK
        uuid transfer_id UK
        timestamptz occurred_at
        timestamptz recorded_at
    }
```

Cardinality describes committed rows. System ledger accounts have no customer account. Each committed ledger account has one booked projection, initialized by V4 triggers. Posted journals have both debit and credit lines. Currency is part of the posting and transfer foreign keys where required. V5 and V7 use deferred checks in addition to foreign keys to enforce exact sealed journal linkage and reversal posting inversion. V8 uses reciprocal foreign keys and an insert guard. Pre-cutover transfers have no expected event ID and cannot acquire a completion event. Every new transfer has exactly one matching event. The consumer receipt and projection commit together in their own schema. Consumer quarantine and replay audit share that boundary. Quarantine deduplicates by logical consumer, Kafka cluster and topic identity, partition, and offset. The outbox retains its release audit independently. Payment links to an Account and matching currency. Its version, pinned simulator instance, allocated send attempt, evidence revision, and latest ambiguous attempt record distinct facts. A Ledger hold inherits its source, currency, and amount from the payment intent. V14 validates the committed hold pair. V16 validates the outcome, confirmation, and reciprocal sealed journal links. V17 limits recovery to one outcome and one reversal work item per payment with a unique payment-and-kind key. V18 and V19 add durable capture, findings, and operator audit. V20 uses deferred checks for the dashed Transfer and Ledger hold charge links. Each retained admission marker binds a charge to the transaction that first inserts the financial operation. The counter aggregates the immutable charges for its customer, currency, and UTC date. V21 gives Notifications its own receipt, effect, quarantine, and replay audit. The dashed receipt relationship describes the guarded atomic commit. See [V3–V21 migrations](../src/main/resources/db/migration).

## Dependency introduction

Phase 1 establishes Kotlin/JVM, Java 21, Gradle Wrapper and Kotlin DSL, Version Catalog, Spring Boot MVC, Jackson Kotlin, Actuator, HikariCP, PostgreSQL, Flyway, jOOQ, JUnit 5, Testcontainers, Spring Modulith, ktlint, Detekt, EditorConfig, Compose, and GitHub Actions. Verify stable version compatibility and reproducible code generation before pinning versions. Phase 2 adds API security and OpenAPI. Phase 3 adds property testing. Phase 4.2 adds Kafka integration and Phase 4.3 adds recovery using PostgreSQL and Actuator. Phase 5 introduces coroutine dependencies if justified by provider I/O, and Phase 7 adds the observability and profiling tools. Use test doubles where they serve the test and keep infrastructure behavior in integration tests.

See [ADR 0003](adr/0003-transaction-and-delivery-boundaries.md) for the transaction and recovery trade-offs.

## Phase 1 runtime and build

The `com.finops` application starts Spring MVC and exposes Actuator health. Readiness includes database connectivity. Liveness observes application state. Runtime HikariCP, Flyway, and jOOQ are wired by Spring Boot using the configured PostgreSQL DataSource. Flyway initializes the `finops` schema and records versioned migration history.

The Gradle build generates Java from the same Flyway migrations on a disposable PostgreSQL instance. The generated namespace `com.finopsdb.jooq` sits outside the application module package root. The architecture test runs `ApplicationModules.verify()` against that root. Business packages and their allowed dependencies enter with their features. See [ADR 0004](adr/0004-foundation-build-and-schema-generation.md).

## Phase 2 account module

The account module owns `finops.account`, customer ownership, EUR currency, lifecycle, and a point-in-time eligibility query. The root package exposes typed IDs and `AccountEligibility.isEligible`. HTTP DTOs, domain mutation, and jOOQ access stay in the module's `internal` subpackage. Spring Security wiring stays in `config`. Modulith detects the account module and verifies cross-module dependencies and access to internals.

Customers open pending accounts and read their own rows. Operators activate, block, and unblock accounts through the admin scope. State changes lock one account row and validate the committed state before updating it. Eligibility is a snapshot for callers. Financial writes must recheck account state under the transaction protocol designed for that operation. See [ADR 0005](adr/0005-account-lifecycle-and-access.md) and the [OpenAPI contract](api/accounts.openapi.yml).

## Phase 3.1 shared monetary model

The shared module exposes `Money` and `Currency` from its root package. The core types have no Spring, Jackson, or persistence dependencies. A module-internal Jackson adapter implements the fixed-scale decimal string contract. Account depends on the shared currency enum and enforces EUR as an account rule. Ledger postings and transfers persist checked minor units and an explicit currency code. See [ADR 0006](adr/0006-money-representation.md).

## Phase 3.2 ledger module

Ledger owns the cash asset, customer deposit liabilities, and immutable posting history. Its public API provides trusted synthetic EUR funding and read-only journal and account history queries. Ledger depends on the public Account eligibility API and Shared Money types. An Account row lock protects funding eligibility through commit. A composite database foreign key connects a liability to its customer account and currency. Account owns customer status and remains independent of Ledger.

A Spring transaction claims the reference, provisions any liability, and assembles and seals the complete journal. PostgreSQL independently protects currency compatibility, positive lines, equal totals, and immutability. Derived totals and customer availability remain separate concerns. See [ADR 0007](adr/0007-ledger-accounting-and-posting.md).

## Phase 3.3 ledger balance projection

PostgreSQL maintains one booked balance per ledger account. V4 backfills existing accounts from sealed history and provisions zero rows for new ledger accounts. Sealing updates projections in the journal transaction using wide deltas and ordered row locks. Ledger retains ownership of postings and projection writes. Account exposes an owner-and-currency query to Ledger, preserving the existing dependency direction. The owner-only endpoint combines the V4 booked projection with [active holds](#phase-52-balance-reservations) to derive availability. Privileged maintenance verifies or rebuilds projections against authoritative postings. See [ADR 0008](adr/0008-ledger-balance-projection.md).


## Phase 3.4 transfer module

Transfer owns immutable completed records and authorized reads. The application service opens one Read Committed transaction through a template. Account locks both customer rows in PostgreSQL UUID order and exposes their owner, currency, and eligibility. Ledger obtains both liability balance locks in ledger UUID order and checks funds and overflow before sealing the debit and credit. The previous projection trigger handles both sides of the booked change. Deferred constraints link each transfer to its exact sealed journal at commit.

Transfer uses the Account and Ledger public APIs. Account remains independent of both financial modules. The database link checks ensure that ordinary SQL writers cannot commit an orphan or a mismatched journal. The actor-scoped business reference protects one financial effect. The gated HTTP adapter enforces ownership of the source and redacts counterparty fields in history. See [ADR 0009](adr/0009-internal-transfer-transaction.md) and the [OpenAPI contract](api/transfers.openapi.yml).


## Phase 3.5 transfer retry

Transfer retains the Account-then-Ledger lock protocol. Each attempt owns a Read Committed transaction. The application considers a new attempt after a confirmed PostgreSQL deadlock or serialization abort only when Spring has completed rollback and released the transaction-bound JDBC resources. The three-attempt limit preserves the actor and business reference and reruns the current eligibility and funds checks. See [ADR 0010](adr/0010-postgresql-transfer-concurrency.md).

## Phase 3.6 transfer idempotency

Transfer stores the customer-scoped key, versioned fingerprint, and original response on the immutable transfer row. Replay shares the transaction and ownership boundary and performs no additional posting. Rejected transfers leave the key available. Transfer routes default to denied outside the test profile and can be activated in verified environments with `finops.transfers.enabled`. See [ADR 0011](adr/0011-transfer-idempotent-replay.md).

## Phase 3.7 transfer reversal

An authorized admin can reverse an eligible internal transfer within seven elapsed days. The reversal locks both Accounts and rechecks eligibility and funds before Ledger appends an exact inverse journal. The original transfer and journal remain immutable. The reversal record, inverse journal, and both projections share one commit. A matching authorized reversal request can replay the committed result. The route has its own activation flag, `finops.transfers.reversals.enabled`. See [ADR 0012](adr/0012-transfer-reversals.md) and the [reversal workflow](architecture-workflows.md#transfer-reversal).

## Phase 4.1 transactional outbox

Transfer writes its completion event through the Outbox append API in the existing financial transaction. Reciprocal PostgreSQL constraints enforce one matching event on every new transfer. Outbox owns event persistence and the guarded claim and acknowledgment operations. These operations commit in independent, short Read Committed transactions, leaving delivery outside the database transaction. Phase 4.1 uses explicit PostgreSQL test workers. See [ADR 0013](adr/0013-transactional-outbox.md) and the [cutover plan](phases/4.1.md#cutover).

## Phase 4.2 Kafka delivery

The publisher sends one event at a time between Outbox claim and acknowledgment commits. The Kafka key is the transfer ID, and the event ID is the stable deduplication identity. The consumer validates the event, commits a receipt and its completion projection with a restricted database role, then commits the offset. It does not read or write authoritative financial tables. Kafka topic permissions identify the trusted publisher. The origin guarantee comes from the transactional outbox and the publisher. See [ADR 0014](adr/0014-kafka-transfer-event-delivery.md) and the [Kafka runbook](kafka-runbook.md).


## Phase 4.3 event failure recovery

Only the affected Kafka partition waits through backoff or a known offset gap. A permanent failure advances after the restricted consumer commits durable quarantine. An operator can replay one quarantined original through the same consumer effect without changing group offsets. A separate permission can release one parked publication so the normal publisher can reclaim it. See [ADR 0015](adr/0015-event-failure-recovery.md).


## Phase 5.1 payment state machine

Payment owns intent and provider knowledge. The internal creation path checks Account ownership and currency. Eligibility and available funds are checked in the [separate reservation transaction](#phase-52-balance-reservations). A guarded PostgreSQL operation applies matching evidence or the latest ambiguous observation after submission has started. Provider evidence can advance while the local lifecycle remains `SUBMISSION_STARTED`. The deterministic in-memory simulator is used by tests. See [ADR 0016](adr/0016-payment-domain-and-state-machine.md).


## Phase 5.2 balance reservations

Payment calls Ledger's public reserve and cancel operations inside a Read Committed transaction. PostgreSQL verifies ownership and version, locks Account → Ledger balance → Payment, then inserts or releases the hold and advances the lifecycle. Ledger sums active holds for availability, and the journal seal enforces the same floor for permitted SQL debits. Production grants enable guarded reserve and cancel calls. The original Phase 5.2 consumption check used an isolated fixture. Phase 5.4 enables the guarded settlement classification for the application. See [ADR 0017](adr/0017-balance-reservations.md).


## Phase 5.3 simulated provider integration

FinOps enables the internal submission coordinator only with explicit configuration. The simulator runs separately and authenticates all HTTP operations. Each process generates a new identity, which FinOps pins before it starts submission. V15 guards start and retry allocation. Only the live winning invocation holds the opaque fence, whose hash is stored in PostgreSQL. HTTP runs after the transaction releases its locks. Evidence commits separately under the current Payment version and existing revision rules. Outcome apply and reversal use a separate transaction. V17 records a dispatch window with start and closes it with the original invocation fence. See [ADR 0018](adr/0018-simulated-provider-integration.md).


## Phase 5.4 payment settlement and reversals

After committed terminal evidence, a trusted caller can explicitly apply the outcome. Success debits the original customer liability and credits existing EUR simulation cash while consuming the hold. Rejection releases the hold without a booked effect. The read-only reversal lookup checks the original instance pin, and its confirmation commits before local reversal. Reversal appends the exact inverse journal and preserves the original settlement and hold. PostgreSQL verifies both directions of the financial links for permitted SQL. [ADR 0019](adr/0019-payment-settlement-and-reversals.md)


## Phase 5.5 payment outcome recovery

Payment owns the default-off recovery worker and durable work state. Submission start and verified reversal confirmation enqueue work in their own commits. The worker claims one due row per instance using PostgreSQL time and skip-locked ordering. It prefers a saved financial result or committed terminal evidence and probes only the pinned status endpoint when evidence is missing. Evidence writes take Payment then work. Apply takes Account, sorted Ledger balances, Payment, then work. The final lease check and deferred commit validation fence the atomic financial effect and work completion. Preserved uncertainty keeps the hold active. Exhaustion, pin mismatch, and evidence conflict surface in restricted diagnostics for reconciliation. [Recovery workflow](architecture-workflows.md#payment-outcome-recovery) · [ADR 0020](adr/0020-payment-outcome-recovery.md)


## Phase 6.1 reconciliation

Reconciliation imports pages from an authenticated immutable simulator export. It freezes internal Payment facts in a bounded capture and persists same-snapshot cross-window lookup results. Findings and their transitions remain separate from Payment's committed evidence. A separately authorized operator can acknowledge, escalate, or requeue a single parked item. Payment and Ledger still own evidence and financial effects. [Reconciliation workflow](architecture-workflows.md#payment-reconciliation) · [ADR 0021](adr/0021-payment-reconciliation.md)


## Phase 6.2 risk assessment

Transfer and Payment share one policy per currency and a gross daily budget per initiating customer and currency. The simulator signs an approval with a key shared only with the restricted PostgreSQL verifier. The application authenticates to the simulator over HTTP and passes the decision into the guarded write. PostgreSQL recomputes the fingerprint from the actual financial record and verifies the HMAC before charging. Financial locks precede the customer/currency budget lock. PostgreSQL samples admission time after taking the budget lock. The evidence needed to audit a charge survives policy changes, key rotation, cancellation, and reversals. See the [design decision](adr/0022-risk-assessment.md), [workflow](architecture-workflows.md#shared-risk-admission), and [operations and cutover runbook](phases/6.2.md#operations-and-cutover).


## Phase 6.3 notifications

Notifications and Transfer Completion read the existing transfer topic in independent groups. Both use the shared Kotlin listener and strict completion codec. PostgreSQL commits each simulated notification with its durable receipt, and Kafka advances only after the effect or matching quarantine commits. Notifications uses no recipient or financial lookup. Its replay authority, raw quarantine, and offsets remain independent, and its activation can change while transfers and existing delivery continue. See [ADR 0023](adr/0023-notifications.md) and the [Kafka runbook](kafka-runbook.md#phase-63-notifications).

## Phase 7.1 local deployment

Compose runs PostgreSQL for a loopback-bound host process. The optional Kind environment runs the same modular monolith behind a ClusterIP Service. FinOps replicas share PostgreSQL and an authenticated Kafka topic. Transfer Completion and Notifications keep separate Kafka groups and PostgreSQL permission boundaries. The infrastructure release supplies PostgreSQL and Kafka and owns their provisioning. The app release supplies the ConfigMap, Deployment, Service, and optional HPA. Namespace credentials and applied database changes survive app uninstall.

```mermaid
flowchart LR
  Dev["Developer on loopback"] --> Forward["kubectl port-forward"]
  subgraph Kind["Named Kind cluster"]
    Client["In-cluster client"] --> App["FinOps ClusterIP Service"]
    App --> Pods["FinOps Deployment · two replicas by default"]
    Config["ConfigMap and scoped Secrets"] --> Pods
    HPA["Optional CPU HPA · two to three replicas"] --> Pods
    Pods --> PG["PostgreSQL Service · one persistent instance"]
    Pods --> Kafka["Authenticated Kafka Service · one persistent broker"]
    Bootstrap["Kafka bootstrap Job"] --> Kafka
    Migration["Migration and grants Job"] --> PG
  end
  Forward -->|One pod selected by the Service| Pods
```

Loopback port forwarding attaches to one pod selected by the Service. The rolling acceptance test sends in-cluster requests to the ClusterIP to exercise routing across replicas. PostgreSQL is part of readiness. Kafka is outside readiness and liveness, so a broker outage leaves authorized transfers available and events recoverable from the outbox. [kubectl port-forward](https://kubernetes.io/docs/reference/kubectl/generated/kubectl_port-forward/) · [Deployment workflow](architecture-workflows.md#kind-deployment) · [Kind charts](../deploy/charts) · [Deployment ADR](adr/0024-local-kind-deployment.md)
