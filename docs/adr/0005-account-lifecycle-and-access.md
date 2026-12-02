# ADR 0005 — Account lifecycle and access

Status: Accepted for Phase 2.

## Lifecycle and ownership

Customers open their own pending EUR accounts and read only their own rows. Admins activate pending accounts, block active accounts, and unblock blocked accounts. A verified JWT with `accounts:customer` or `accounts:admin` grants the corresponding capability. Customer ownership comes from a UUID subject. Local and test profiles use synthetic HS256 tokens with a fixed issuer and audience. Outside those profiles, Spring Boot discovers verification keys from the configured issuer and validates the configured audience. Keep the synthetic issuer and local signing key isolated from the deployed profile. Spring Security maps JWT scopes to authorities. [Spring Security resource server](https://docs.spring.io/spring-security/reference/6.5/servlet/oauth2/resource-server/jwt.html)

The domain reserves `CLOSED` as a terminal state. The API has no closure route and the database rejects persisting that state. Closure will require zero booked balance and reservations, no unresolved payments, and no outstanding obligations. The closing operation must coordinate with concurrent financial writes. An eligibility lookup reports current account status and provides no transactional guarantee about a later write.

## Representation and persistence

A regular immutable account class has named creation and restoration paths and a constrained transition method. A data class would expose generated copying that could allow arbitrary changes to status if the fields were copy parameters. Three actions form a small transition table, so enum states and actions suffice. Sealed states would fit state-specific payloads. A state machine engine would add configuration without removing any current branch or invariant.

PostgreSQL uses UUIDs, `timestamptz`, and constrained text for status and currency. jOOQ maps generated Java fields to UUID, string, and offset date-time types. The repository converts these to Kotlin IDs, enums, and instants. PostgreSQL enums would provide PostgreSQL-native typed values but make removing or restructuring values more involved. A check constraint keeps the allowed states visible in Flyway and makes the closure gate explicit. Customer IDs reference the authenticated synthetic identity namespace. Customer records and an identity foreign key are outside this module.

## Transactions and alternatives

Account creation and lifecycle changes run through Spring service transactions. A lifecycle change locks one row with `SELECT FOR UPDATE` at Read Committed. After a competing transaction commits, the waiter obtains the lock and evaluates the updated state. A duplicate activation returns a conflict. An invalid action leaves state untouched. The lock lasts through commit or rollback. The operation has no external calls. [PostgreSQL 17 row locks](https://www.postgresql.org/docs/17/explicit-locking.html)

A conditional update could encode a transition's expected state into the SQL predicate, but would need extra work to distinguish missing rows from conflicts and keep the SQL rules aligned with the domain. Optimistic locking could add a version column and detect stale writes, with a policy for retries. A single pessimistic lock keeps the lifecycle check and write consistent without version bookkeeping. Future financial operations must choose and test a shared lock order and transaction protocol.

Use offset pagination bounded to 10,000 rows of offset and 100 results per page. The customer, creation time, and ID index supports the filter and deterministic ordering. Concurrent inserts can shift page boundaries. Durable admin audit records, an operational admin identity lifecycle, and live issuer integration verification remain follow-up work.

## Transfer eligibility

Phase 3.4 extends the Account public API with a two-account eligibility read under row locks. PostgreSQL acquires the locks in UUID order. Transfers check the two committed states and source ownership on that transaction. Operator lifecycle changes use the same rows. See [ADR 0009](0009-internal-transfer-transaction.md).
