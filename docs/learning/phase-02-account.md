# Phase 2 — Account management

## Learning objectives

Trace a bearer-authenticated MVC request through Kotlin DTO validation and a transactional jOOQ write. Explain how Kotlin value classes, a regular immutable class, enums, and sealed outcomes protect different parts of the design. Verify ownership and module boundaries independently of domain invariants. Use PostgreSQL to observe concurrent lifecycle behavior.

## Responsibilities and public API

The account module owns account IDs, owner IDs, currency, lifecycle, timestamps, and eligibility. [AccountEligibility](../../src/main/kotlin/com/finops/account/AccountEligibility.kt) and [typed IDs](../../src/main/kotlin/com/finops/account/AccountIdentifiers.kt) form the module API. `isEligible` answers whether the account exists and is active at lookup time. Financial callers must recheck under their write transaction. The [HTTP OpenAPI contract](../api/accounts.openapi.yml) covers create, owner retrieval and listing, and admin lifecycle actions. Account balances and funding belong to Ledger.

The [module boundary test](../../src/test/kotlin/com/finops/ArchitectureTest.kt) verifies the detected account module, exposed eligibility API, concealed HTTP and jOOQ adapters, and the dependency graph. Kotlin `internal` limits compilation-module visibility. Spring Modulith uses packages to prevent cross-module references to internals and to detect cycles.

## Domain and lifecycle

| State | Allowed action | Result | Authority | Eligible |
| --- | --- | --- | --- | --- |
| New account | Create in EUR | PENDING | Authenticated customer | No |
| PENDING | Activate | ACTIVE | Admin | No |
| ACTIVE | Block | BLOCKED | Admin | Yes |
| BLOCKED | Unblock | ACTIVE | Admin | No |
| CLOSED | None | Terminal | Future closing policy | No |

Other transitions are rejected. The database refuses to store `CLOSED` in Phase 2. A future closure transaction must verify zero booked balance and reservations, no unresolved payments, and no outstanding obligations, and coordinate with new financial operations.

[Account.kt](../../src/main/kotlin/com/finops/account/internal/Account.kt) uses a private constructor and immutable properties. `open` sets the initial state, `restore` validates persisted timestamps, and `transition` returns a new account for a legal move. Restoring has one narrow static analysis suppression to keep all six persisted fields visible at the mapping boundary. Kotlin `val` prevents reassignment. The account's UUIDs, enums, and instants are also immutable. A `val` that referred to a mutable collection would still allow contents to change. Data classes fit DTOs where structural equality and copying are convenient. Copying an account with a new status could skip its transition rules. Enums keep this finite transition table small. Payload-carrying sealed states or a framework would be justified if the workflow became richer.

Value classes make `AccountId` and `CustomerId` distinct at Kotlin call sites while wrapping UUID. Kotlin can lower them to UUID in non-null, concrete positions. Nullable values, generics, interface use, and other representation boundaries can box them. JVM signatures can be mangled, so a Kotlin value-class API should not be assumed to be a Java-friendly API. Jackson binds plain strings and UUIDs in DTOs. The repository extracts the UUID for jOOQ and reconstructs wrappers at the domain boundary. Neither framework must infer value-class behavior.

## Request walkthrough

1. **Authentication.** [ApiSecurity.kt](../../src/main/kotlin/com/finops/config/ApiSecurity.kt) configures Spring Security's stateless OAuth2 Resource Server. Its bearer filter verifies JWT claims and maps scopes to authorities. Local JWTs validate signature, issuer, audience, and expiry. The configured external issuer and audience apply outside local and test. Authorization runs before MVC argument binding. Tokens are sent in the header, so this API has no browser-session authentication or CSRF token flow.
2. **MVC and validation.** [AccountController.kt](../../src/main/kotlin/com/finops/account/internal/AccountController.kt) receives `Jwt` through `@AuthenticationPrincipal`. Jackson reads the request into a Kotlin data class and handles nullable and defaulted constructor arguments with Jackson Kotlin. MVC invokes Bean Validation on the DTO. `@field:` puts constraints on the object fields Validator inspects. Constraints attached only to constructor parameters do not validate the already-constructed DTO. The controller parses the authorized subject as a UUID and uses it as the owner. Clients cannot select the owner through JSON. A syntactically valid unsupported currency returns 422.
3. **Application and transaction.** Constructor injection gives the controller the Spring-managed [AccountService](../../src/main/kotlin/com/finops/account/internal/AccountService.kt). Its proxied `open` method starts a transaction, creates a pending account with a UUID and UTC instant, and inserts it. The Kotlin Spring plugin opens the service where subclass proxying needs it. The transaction commits before the controller returns 201 with a `Location` and response DTO.
4. **SQL and mapping.** [PostgresAccountRepository.kt](../../src/main/kotlin/com/finops/account/internal/PostgresAccountRepository.kt) uses generated `ACCOUNT` fields and `DSLContext`. jOOQ builds SQL and binds parameters, then runs the statement through Boot's transaction-aware JDBC integration. The repository converts PostgreSQL offset date-times to instants and checks generated Java platform types before constructing Kotlin domain objects. A database `NOT NULL` constraint protects persisted rows. Kotlin cannot infer that constraint from an unannotated Java getter. With jOOQ the chosen SQL, lock clause, and affected row count remain explicit. JPA typically coordinates writes through entity state and a persistence context.
5. **Failures.** [AccountErrors.kt](../../src/main/kotlin/com/finops/account/internal/AccountErrors.kt) returns problem responses. The security filter handlers write the same media type before MVC. Missing authentication is 401. Wrong scope is 403. Non-owner reads use the same 404 and message as absent accounts. Invalid lifecycle changes return 409. Infrastructure exceptions produce a generic 500. The service uses a sealed result for the three expected transition outcomes. The controller's exhaustive `when` smart casts a successful outcome. Nullable lookup results work when absence is the only expected negative case. Exceptions suit unexpected failures. Kotlin `Result` represents success or an exception and does not by itself distinguish the expected business outcomes.

[The migration](../../src/main/resources/db/migration/V2__create_account.sql) uses UUID primary key and customer ID, constrained text for currency and status, and `timestamptz` for timestamps. A composite index matches the owner filter and deterministic creation-time and ID ordering. No Customer table is needed because identity is represented by the authenticated subject. See the [schema and concurrency ADR](../adr/0005-account-lifecycle-and-access.md).

## Lifecycle transaction behavior

A lifecycle call starts or joins a Spring transaction. At Read Committed, the service reads the current state using a row lock and applies the domain transition. A waiting transaction rechecks the state after the first commit. A rejected operation returns normally before writing, so committing it has no mutation to preserve. An uncaught runtime exception triggers rollback by default. A caller that catches an exception or invokes a transactional method within the same target object can change that behavior. A Spring read-only transaction is a transaction setting and optimization hint. Its presence does not enforce domain immutability or replace PostgreSQL privileges.

The [persistence tests](../../src/test/kotlin/com/finops/account/internal/AccountPersistenceIntegrationTest.kt) observe actual PostgreSQL blocking and rollback. The [API tests](../../src/test/kotlin/com/finops/account/internal/AccountApiIntegrationTest.kt) use signed JWTs and a real MVC server. The [domain tests](../../src/test/kotlin/com/finops/account/internal/AccountTest.kt) exercise valid and rejected state/action pairs without infrastructure. See [Spring transaction annotation semantics](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/annotations.html) and [PostgreSQL 17 Read Committed](https://www.postgresql.org/docs/17/transaction-iso.html).

## Hands-on exercises

### 1. Kotlin type safety

- **Objective:** Observe the difference between Kotlin type checks and JVM representation.
- **Files:** [AccountIdentifiers.kt](../../src/main/kotlin/com/finops/account/AccountIdentifiers.kt), [AccountEligibility.kt](../../src/main/kotlin/com/finops/account/AccountEligibility.kt).
- **Instructions:** On a scratch branch, pass a `CustomerId` to `isEligible` and run `./gradlew compileKotlin`. Undo the change. Use `javap -p -classpath build/classes/kotlin/main com.finops.account.AccountId com.finops.account.AccountEligibility`. Add a temporary method that accepts an ID through a nullable or generic position and compare its signature.
- **Expected observations:** The Kotlin compiler rejects the ID swap. JVM signatures can use UUIDs or boxed values and can have mangled names.
- **Investigate:** What does Java see in each case? Which call sites force boxing?

### 2. Domain invariants

- **Objective:** Identify the operations that can create or change an account.
- **Files:** [Account.kt](../../src/main/kotlin/com/finops/account/internal/Account.kt), [AccountTest.kt](../../src/test/kotlin/com/finops/account/internal/AccountTest.kt).
- **Instructions:** Try constructing an active account from ordinary creation code, updating an existing account's status, and copying the account. Add a test for a new invalid transition or timestamp case.
- **Expected observations:** Constructor and property visibility limit direct state changes. Illegal transitions leave the current account unchanged.
- **Investigate:** Which assumptions does the restoration path trust? What would change with a public generated `copy` method?

### 3. Kotlin and Bean Validation

- **Objective:** Diagnose a constraint whose annotation is present at the wrong JVM target.
- **Files:** [AccountController.kt](../../src/main/kotlin/com/finops/account/internal/AccountController.kt), [AccountApiIntegrationTest.kt](../../src/test/kotlin/com/finops/account/internal/AccountApiIntegrationTest.kt).
- **Instructions:** On a scratch branch, move the currency constraints from `@field:` to `@param:`. Run `./gradlew test --tests '*AccountApiIntegrationTest'` and compare invalid body responses. Inspect annotation placement with `javap -v`.
- **Expected observations:** Changing the targets can alter whether MVC reports invalid input before the controller interprets the currency.
- **Investigate:** Why does a constructor annotation have different validation behavior? Where does Jackson run?

### 4. jOOQ and database constraints

- **Objective:** Compare compile-time SQL typing with PostgreSQL data validation.
- **Files:** [V2 migration](../../src/main/resources/db/migration/V2__create_account.sql), [AccountPersistenceIntegrationTest.kt](../../src/test/kotlin/com/finops/account/internal/AccountPersistenceIntegrationTest.kt).
- **Instructions:** Run `./gradlew generateJooq` and inspect generated account fields. Write a Testcontainers case that attempts an unsupported currency or state through a raw generated field. Run `./gradlew test --tests '*AccountPersistenceIntegrationTest'`.
- **Expected observations:** A string literal can be type-correct for jOOQ and still violate a SQL check constraint.
- **Investigate:** Which guarantees come from the domain, generated field types, and the database respectively?

### 5. Transactions and concurrency

- **Objective:** See a competing write wait, re-read, and reject a stale expectation.
- **Files:** [AccountService.kt](../../src/main/kotlin/com/finops/account/internal/AccountService.kt), [AccountPersistenceIntegrationTest.kt](../../src/test/kotlin/com/finops/account/internal/AccountPersistenceIntegrationTest.kt).
- **Instructions:** Run the persistence tests. Set breakpoints around the row lock and first commit. Inspect `pg_blocking_pids` from another connection. On a scratch branch, replace the locking read with an ordinary read and observe the concurrency test.
- **Expected observations:** The production path holds the lock until transaction end and rejects the second activation once state is active.
- **Investigate:** What changes when the first transaction rolls back? How would optimistic locking change the test?

### 6. Authorization

- **Objective:** Verify owner isolation separately from scope-based access.
- **Files:** [ApiSecurity.kt](../../src/main/kotlin/com/finops/config/ApiSecurity.kt), [AccountController.kt](../../src/main/kotlin/com/finops/account/internal/AccountController.kt), [AccountApiIntegrationTest.kt](../../src/test/kotlin/com/finops/account/internal/AccountApiIntegrationTest.kt).
- **Instructions:** Start the local app using the [README](../../README.md). Mint two customer tokens for different UUIDs. Create an account with one and retrieve it with both. Write an additional integration test for an authorization case such as an authentic token with no account scopes.
- **Expected observations:** An authenticated customer can retrieve their own account, while another customer sees 404. Authentication alone does not grant account capabilities.
- **Investigate:** Where are scope and ownership checked? Why do absent accounts and cross-owner reads share a response?

## Knowledge check

1. When can `AccountId` be lowered to UUID? What changes if it crosses a generic, nullable, or Java boundary?
2. Which invariants would an unrestricted account data class `copy` endanger? How does this implementation protect them?
3. What guarantees does Kotlin `val` provide, and what would change if the account held a mutable collection?
4. Why do generated jOOQ getters still require care even for PostgreSQL `NOT NULL` columns?
5. Why does the lifecycle use enums while application outcomes use a sealed interface? Where does the compiler check exhaustiveness?
6. Why use `@field:` for currency constraints? What does Jackson do before Bean Validation gets the DTO?
7. Trace the create request from servlet filter to controller response. When is the bearer subject converted to a customer ID?
8. What prevents a customer-supplied owner ID, valid token with the wrong scope, or another owner's account ID from granting access?
9. How do Spring service proxies and propagation change the effect of normal rejections, runtime exceptions, and self-invocation?
10. Compare jOOQ and JPA for enforcing the row lock and checking the number of updated rows.
11. Which database constraints protect the account table? Which domain rules need a transaction or application logic?
12. How would a duplicate activation behave with a conditional update, optimistic locking, or the chosen row lock?
13. How does Modulith enforce package boundaries when Kotlin `internal` spans the compilation module?
14. Why is current account eligibility insufficient to authorize a financial write? What must a future closing transaction verify?

## Limitations and remaining learning

EUR is the only supported account currency. Offset pagination can shift under concurrent inserts. Local synthetic credentials are for loopback development and tests. External issuer integration and durable admin audit are follow-up work. Phase 2 does not calculate financial eligibility beyond account status. Learner completion awaits demonstrated reasoning or completed exercises. The [progress log](../implementation-progress.md) records implementation evidence separately.

Phase 3.1 moved currency metadata to the shared enum. The account model, API, and database still enforce EUR. See the [Money and Currency guide](phase-03.1-money-and-currency.md).

Phase 3.2 added a transaction-required Account eligibility API for Ledger. Funding locks the same customer row as activation and blocking. The existing snapshot method continues to support point-in-time queries. Ledger owns lazy liability provisioning and depends on Account's public API. See the [ledger guide](phase-03.2-double-entry-ledger.md).
