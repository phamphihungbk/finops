# Phase 3.4 — Internal transfers

Implementation evidence is recorded in [progress](../implementation-progress.md#phase-34-verification). Learning completion requires a learner walkthrough, exercises, and a knowledge check. See the [learning workflow](workflow.md).

## Walkthrough

1. **Authenticate and decode.** [ApiSecurity](../../src/main/kotlin/com/finops/config/ApiSecurity.kt) allows the transfer routes only under the test profile and requires the customer scope. The existing JWT validation verifies the issuer, audience, signature, and expiry for synthetic tokens. [TransferController](../../src/main/kotlin/com/finops/transfer/internal/TransferController.kt) obtains the actor from the JWT subject, parses typed account IDs and a UUID reference, and enforces a string JSON amount. [Money](../../src/main/kotlin/com/finops/shared/Money.kt) converts the amount to exact minor units. The request supplies no customer identity.
2. **Begin one transaction.** [TransferService](../../src/main/kotlin/com/finops/transfer/TransferService.kt) validates the amount sign and distinct accounts before entering a Read Committed `TransactionTemplate`. The external `NEVER` proxy rejects callers with an ambient transaction. The Kotlin Spring plugin opens the service for proxying. The template callback runs where it is invoked, so the private coordinator needs no proxy interception.
3. **Lock and authorize.** [AccountEligibility](../../src/main/kotlin/com/finops/account/AccountEligibility.kt) requires the existing transaction. [PostgresAccountRepository](../../src/main/kotlin/com/finops/account/internal/PostgresAccountRepository.kt) selects both account rows in database UUID order with `FOR UPDATE`. That order is shared across transfer directions. Lifecycle mutations lock the same records. The service validates source ownership, checks for a prior reference, then checks that both accounts are active and their currencies match the amount.
4. **Claim the business operation.** [Transfer](../../src/main/kotlin/com/finops/transfer/Transfer.kt) carries the immutable command, actor, internal ID, journal ID, and logical UTC timestamps. The [repository](../../src/main/kotlin/com/finops/transfer/internal/PostgresTransferRepository.kt) inserts the completed record provisionally. A uniqueness conflict can occur even for disjoint account pairs. `ON CONFLICT DO NOTHING` leaves the transaction usable for a fresh read of the accepted request. Amount spelling is immaterial once parsed to minor units.
5. **Lock and move funds.** [LedgerTransfers](../../src/main/kotlin/com/finops/ledger/LedgerTransfers.kt) participates with `MANDATORY`. It locates the sending liability, provisions the recipient liability when needed, and reads both projections through the database lock function. This check uses current booked minor units, which equal available funds in this phase. The recipient range check uses subtraction so checking the limit itself cannot overflow. The transfer debits the sender's credit-normal liability and credits the recipient's by the same amount.
6. **Seal and commit.** [PostgresLedgerRepository](../../src/main/kotlin/com/finops/ledger/internal/PostgresLedgerRepository.kt) writes the journal and seals it. [V4](../../src/main/resources/db/migration/V4__project_ledger_balances.sql) updates both projections and independently checks the bounds. [V5](../../src/main/resources/db/migration/V5__internal_transfers.sql) narrows the transfer shape to two distinct customer liability lines and checks linkage, owner, currency, direction, and magnitude at commit. Spring binds the connection to the calling thread. jOOQ uses it for Account locks, the transfer insert, and all Ledger writes. [FoundationIntegrationTest](../../src/test/kotlin/com/finops/FoundationIntegrationTest.kt) compares PostgreSQL backend PIDs for jOOQ and JDBC.
7. **Return a result or roll back.** A completed result reaches the HTTP 201 mapper after the template commits. A Ledger rejection throws across the transaction boundary so it can undo the reference claim and any recipient provisioning. Outside the template, the façade converts it to a sealed result. Kotlin's exhaustive `when` keeps outcome handling explicit. Known abort SQLSTATEs become 503 and other storage failures become sanitized 500. The HTTP adapter has no retry loop.
8. **Read and audit.** [TransferQueries](../../src/main/kotlin/com/finops/transfer/internal/TransferQueries.kt) checks visibility and loads committed history in one repeatable-read snapshot. The requested account anchors incoming or outgoing direction. Counterparty account IDs and the initiator's reference are redacted according to ownership. Internal audit can follow `transfer.journal_entry_id` to the journal. The reverse correlation is `journal_entry.business_reference = transfer.id` for `INTERNAL_TRANSFER`. Verify projections against the [independent SQL aggregate](../../scripts/verify-ledger-balances.sql). See the [HTTP contract](../api/transfers.openapi.yml) and [ADR 0009](../adr/0009-internal-transfer-transaction.md).

At Read Committed, a waiting lock can return a newly committed row. The subsequent balance check runs with those locks held. A conditional decrement can enforce a single row bound if the balance row is authoritative. Here sealed journal entries are authoritative and the balance trigger is the projection writer. Separate transactions would expose a split commit and can block on locks or references owned by the outer transaction. A Saga addresses independent transactional resources with forward recovery or compensation. This transaction has one PostgreSQL resource and no external side effects. [PostgreSQL isolation](https://www.postgresql.org/docs/17/transaction-iso.html) · [Spring propagation](https://docs.spring.io/spring-framework/reference/6.2/data-access/transaction/declarative/tx-propagation.html) · [Spring proxy semantics](https://docs.spring.io/spring-framework/reference/6.2/core/aop/proxying.html)

## Module dependencies

```mermaid
flowchart LR
  MVC[Transfer HTTP adapter] --> T[Transfer orchestration and history]
  T --> A[Account ownership and eligibility]
  T --> L[Ledger journal and projections]
  L --> A
  T --> S[Shared Money]
  L --> S
  A --> S
```

## Successful transfer

```mermaid
sequenceDiagram
  participant C as Customer
  participant T as Transfer
  participant A as Account
  participant L as Ledger
  participant P as PostgreSQL
  C->>T: Authenticated command
  T->>P: Begin Read Committed transaction
  T->>A: Lock account pair and read eligibility
  A->>P: Ordered account locks
  T->>P: Claim actor and reference
  T->>L: Post internal transfer
  L->>P: Lock both liability projections
  L->>P: Debit sender, credit recipient, seal
  P->>P: Update both projections
  T->>P: Commit and verify deferred links
  T-->>C: 201 Completed
```

## Insufficient funds

```mermaid
flowchart LR
  A[Authorized accounts] --> B[Provisional claim and possible recipient provisioning]
  B --> C[Read locked sender balance]
  C --> D{Funds sufficient?}
  D -->|No| E[Raise typed Ledger rejection]
  E --> F[Roll back transaction]
  F --> G[Return insufficient funds]
  D -->|Yes| H[Continue toward seal]
```

## Failure at commit

```mermaid
sequenceDiagram
  participant T as Transfer
  participant P as PostgreSQL
  T->>P: Insert transfer, journal, and both legs
  T->>P: Seal and update projections
  T->>P: Commit
  P-->>T: Deferred constraint failure
  Note over T,P: Transfer, journal, postings, and projections roll back together
  T-->>T: Map sanitized infrastructure failure
```

## Transfer lifecycle

```mermaid
stateDiagram-v2
  [*] --> Evaluating: Incoming command
  Evaluating --> Rejected: Failed validation or duplicate
  Evaluating --> Provisional: Actor reference claimed
  Provisional --> Rejected: Rollback
  Provisional --> COMPLETED: Journal and transfer commit
  Rejected --> [*]
```

Evaluating, Provisional, and Rejected describe an attempt. Only COMPLETED is a committed transfer status.

## Exercises

Use disposable PostgreSQL data and revert experimental code changes. Run a focused integration suite with `./gradlew test --tests '*TransferIntegrationTest'`. Read its JUnit XML and PostgreSQL state after each run.

### 1. Find the transaction boundary

**Objective.** Trace the JDBC connection through all three modules.

**Files.** [TransferService](../../src/main/kotlin/com/finops/transfer/TransferService.kt), [LedgerTransfers](../../src/main/kotlin/com/finops/ledger/LedgerTransfers.kt), [FoundationIntegrationTest](../../src/test/kotlin/com/finops/FoundationIntegrationTest.kt).

**Instructions.** Trace each query and lock in the happy-path test. Add temporary PID logging for the services. Run a disposable test variant with `REQUIRES_NEW` on Ledger and set a short lock timeout in the test database before you exercise it.

**Expected observations.** The normal path shares one PID. A separate physical transaction can wait on locks or deferred links owned by the outer transaction.

**Investigate.** Which lock or reference creates the dependency? When could Ledger commit independently in a design with no database link?

### 2. Book both sides

**Objective.** Relate liability normal side to customer balances.

**Files.** [LedgerTransfers](../../src/main/kotlin/com/finops/ledger/LedgerTransfers.kt), [V4](../../src/main/resources/db/migration/V4__project_ledger_balances.sql), [TransferIntegrationTest](../../src/test/kotlin/com/finops/transfer/TransferIntegrationTest.kt).

**Instructions.** Start three accounts at EUR 100, 50, and 0 in a disposable test. Predict the ledger entries for A sending B EUR 30, then B sending C EUR 10. Run the operations, query the journal by its source and reference, and run `scripts/verify-ledger-balances.sql` against that database.

**Expected observations.** Each send has two opposing normal-side effects, and the total EUR amount stays fixed.

**Investigate.** Why does a debit reduce the sender's liability? How would a fee or external settlement change the conservation calculation?

### 3. Fail after seal

**Objective.** Verify that a commit failure rolls back projection writes.

**Files.** [TransferIntegrationTest](../../src/test/kotlin/com/finops/transfer/TransferIntegrationTest.kt), [V5](../../src/main/resources/db/migration/V5__internal_transfers.sql).

**Instructions.** Run the deferred fault-injection test. Inspect the journal, postings, transfer row, recipient liability, and both balances from a fresh transaction. Compare with a failure injected before the seal.

**Expected observations.** Both failures preserve committed balances. The deferred test reaches a sealed journal inside the open transaction.

**Investigate.** Which evidence proves the balance update had occurred before the abort? Can the caller reuse the business reference and why?

### 4. Race two debits

**Objective.** Observe a lock wait and revalidation under Read Committed.

**Files.** [TransferIntegrationTest](../../src/test/kotlin/com/finops/transfer/TransferIntegrationTest.kt), [PostgresAccountRepository](../../src/main/kotlin/com/finops/account/internal/PostgresAccountRepository.kt), [V5](../../src/main/resources/db/migration/V5__internal_transfers.sql).

**Instructions.** Run the two-worker overspending test. Add a test latch after the first account lock to make the competing wait observable. While it waits, inspect `pg_stat_activity` and `pg_blocking_pids(pid)`.

**Expected observations.** One worker waits and eventually sees the committed balance. Only one transfer settles.

**Investigate.** Which resource blocks first? Does reversing the payment direction reverse the lock acquisition order?

### 5. Inspect the Spring proxies

**Objective.** Distinguish annotation interception from programmatic transactions.

**Files.** [TransferService](../../src/main/kotlin/com/finops/transfer/TransferService.kt), [AccountEligibility](../../src/main/kotlin/com/finops/account/AccountEligibility.kt), [LedgerTransfers](../../src/main/kotlin/com/finops/ledger/LedgerTransfers.kt).

**Instructions.** In an isolated test, inspect the injected bean with `AopUtils.isAopProxy` and track `TransactionSynchronizationManager.isActualTransactionActive()`. Compare an external annotated call with a temporary same-instance call.

**Expected observations.** Calls through the proxy enforce propagation. A self-invoked method runs on the target directly. The transaction template still acts where invoked.

**Investigate.** Which guards would disappear if annotation-driven interception were bypassed? Where would a `REQUIRED` wrapper change ownership of the physical transaction?

### 6. Model a rejection

**Objective.** Compare return values and exceptions at a transaction boundary.

**Files.** [Transfer](../../src/main/kotlin/com/finops/transfer/Transfer.kt), [TransferService](../../src/main/kotlin/com/finops/transfer/TransferService.kt), [TransferController](../../src/main/kotlin/com/finops/transfer/internal/TransferController.kt).

**Instructions.** Sketch variants using a domain exception, sealed result, and Kotlin `Result`. In a disposable test, move the rejection conversion inside the transaction callback and run the rejected-transfer scenario.

**Expected observations.** A normal return can allow commit unless the transaction is marked rollback-only or a constraint rejects the pending data.

**Investigate.** Where should expected failures become HTTP problems? Which representation makes it easiest to accidentally catch and convert an infrastructure failure?

### 7. Race a duplicate reference

**Objective.** Distinguish one financial effect from safe response replay.

**Files.** [PostgresTransferRepository](../../src/main/kotlin/com/finops/transfer/internal/PostgresTransferRepository.kt), [V5](../../src/main/resources/db/migration/V5__internal_transfers.sql), [TransferIntegrationTest](../../src/test/kotlin/com/finops/transfer/TransferIntegrationTest.kt).

**Instructions.** Race exact duplicates, then use disjoint account pairs with the same actor and reference. Count the resulting transfer rows, journal headers, and signed balance effects.

**Expected observations.** The exact match and changed command map to distinct outcomes. Both races produce one effect.

**Investigate.** Why is a pre-read insufficient? What additional result data and ownership checks would Phase 3.6 need?

### 8. Verify module boundaries

**Objective.** See where Kotlin visibility and Modulith each enforce design.

**Files.** [ArchitectureTest](../../src/test/kotlin/com/finops/ArchitectureTest.kt), [TransferService](../../src/main/kotlin/com/finops/transfer/TransferService.kt), [PostgresLedgerRepository](../../src/main/kotlin/com/finops/ledger/internal/PostgresLedgerRepository.kt).

**Instructions.** Run `./gradlew test --tests '*ArchitectureTest'`. In an isolated edit, make Transfer depend on an internal Ledger repository and rerun. Remove the edit.

**Expected observations.** Kotlin can compile an internal reference inside the same Gradle module. Modulith reports access to a non-exposed module type.

**Investigate.** Where is the intended public posting contract? Which parts of the SQL boundary are outside Modulith's verification?

## Knowledge check

1. Where should orchestration live when one operation needs Account eligibility, Ledger posting, and Transfer history?
2. Which two liability entries represent an internal transfer, and why is the system cash account absent?
3. Which currency, fee, and scope assumptions make the conservation assertion valid?
4. Which writes must share the same transaction, and what should the client learn when commit fails?
5. Which invariants should the application service delegate, and which belong to its own operation?
6. What physical PostgreSQL transaction does `MANDATORY` use here and how does Spring enforce it?
7. How do `REQUIRED` and `REQUIRES_NEW` differ for visibility, rollback, and locks in this flow?
8. How would same-instance invocation change the behavior of `NEVER` or `MANDATORY`?
9. Where should a typed business rejection become a normal return value, and how would rollback-only affect an outer caller?
10. How would you prove from PostgreSQL that Account, Ledger, and Transfer jOOQ statements use one transaction?
11. Which locks prevent concurrent overspending and how do you observe the wait deterministically?
12. How would you design a conditional debit update, and what conflicts would it create with this seal-driven projection?
13. Which races does the reference constraint close, and why do those guarantees fall short of full idempotency?
14. What operational and consistency trade-offs would splitting these modules into separately deployed services create?
15. When would a Saga become appropriate, and how would its recovery semantics differ from PostgreSQL rollback?

## Remaining limits

The adapter is test-only. Full concurrency recovery and retry, replay-safe idempotency, reversals, reservations, and external transfers have later phases. Offset history can shift between page requests and performs bounded ownership lookups for counterparty redaction. Timestamps record logical operation time and have no commit-order guarantee. This phase validates PostgreSQL 17 behavior in disposable infrastructure. It provides no production throughput measurements.
