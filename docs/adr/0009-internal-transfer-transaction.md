# ADR 0009 — Internal transfer transaction, eligibility, and identity

Accepted after explicit Phase 3.4 design approval.

## Business lifecycle and ownership

Transfer records carry typed operation, account, customer, and journal identifiers. A transfer exists only as an immutable `COMPLETED` record. Its direction is part of the command. Creation and completion timestamps are UTC operation timestamps at PostgreSQL precision. They carry no guarantee about commit order. Rejected operations leave no financial record and release the reference.

The authenticated customer must own the source. Both accounts must be active, distinct, and in the currency specified by the positive, exact Money amount. Customer accounts currently support EUR. Customers may send to another customer's active account by UUID. The recipient's identity stays private. A missing or unowned source returns the same problem. Missing and inactive destinations share a generic business rejection. Successful sends confirm that the submitted destination was available.

Account owns eligibility, currency, and ownership. Ledger owns liabilities, posting, projections, and funds verification. Transfer owns orchestration, the business reference, and its committed history. The Transfer module depends on public Account, Ledger, and Shared APIs. Ledger stays independent of Transfer at the Kotlin module boundary. PostgreSQL verifies the reciprocal link between their persisted records at commit.

## Transaction and concurrency

[TransferService](../../src/main/kotlin/com/finops/transfer/TransferService.kt) uses an intercepted `NEVER` entry and a Read Committed transaction template. This ensures the service owns the physical transaction and maps a typed Ledger rejection only after rollback. Account and Ledger use `MANDATORY` through separate Spring proxies. jOOQ uses the same Spring-bound JDBC connection. Calls remain sequential on the request thread. A 201 response occurs after commit, including deferred checks. [Spring transaction propagation](https://docs.spring.io/spring-framework/reference/6.2/data-access/transaction/declarative/tx-propagation.html) · [Spring transaction template](https://docs.spring.io/spring-framework/reference/6.2/data-access/transaction/programmatic.html)

1. Lock both customer Account rows in PostgreSQL UUID order, then check ownership, existing reference, and current eligibility. A lifecycle change locks the same row.
2. Claim the unique actor and reference by inserting a provisional transfer row inside the open transaction.
3. Ledger locates the sender liability and provisions the recipient liability when needed. It locks both balance projection rows in ledger-account UUID order and checks current funds and recipient range. With no holds, available equals booked.
4. Insert an internal-transfer journal with exactly one debit on the sender liability and one credit on the recipient liability. The journal's business reference holds the internal transfer ID. Sealing invokes the V4 projection writer, which also guards final balances.
5. The V5 deferred foreign key and two constraint triggers verify that each transfer and internal-transfer journal match, including source owner, currency, correlation, seal, posting roles, amounts, and accounts. PostgreSQL releases all locks at the transaction boundary. [PostgreSQL Read Committed](https://www.postgresql.org/docs/17/transaction-iso.html#XACT-READ-COMMITTED)

A narrow migration-owned function exposes only lock-and-read for the two projections to the dedicated runtime role. The runtime can select projections and seal a journal. Projection writes remain in the database trigger. Apply the [runtime grants](../../scripts/grant-ledger-runtime.sql) after V5.

Checking an unlocked projection would allow two requests to observe the same funds. A conditional decrement can enforce a single row's bound, but direct application updates would introduce a second projection writer alongside the seal. The chosen design keeps the multi-row operation and the seal in one transaction. `REQUIRES_NEW` for Ledger would split commit and rollback and could wait on the outer transaction's own locks or uncommitted references. Separate services with independent databases would require compensating workflows and intermediate states. The current business operation fits a PostgreSQL transaction.

## Duplicate references and exposure

`UNIQUE (initiated_by, business_reference)` closes the race even across disjoint account pairs. `INSERT ... ON CONFLICT DO NOTHING` arbitrates between transactions. The losing transaction reads the committed row in a fresh Read Committed statement. Compare source, destination, currency, and exact minor units. An equivalent command returns `duplicate-reference`. A changed command returns `conflicting-reference`. Both return HTTP 409. A reference can be used again after a rejected or rolled-back attempt. Phase 3.6 will define full request idempotency, including stored outcomes and replay.

The [HTTP contract](../api/transfers.openapi.yml) is active only under the test profile and uses customer-scoped JWTs. Normal profiles deny the routes before MVC. Synthetic subjects stand in for registered customers and provide no evidence about live issuer or identity integration. [ADR 0010](0010-postgresql-transfer-concurrency.md) records the Phase 3.5 lock protocol and bounded retry after confirmed rollback. Phase 3.6 covers API activation prerequisites. Deadlock or serialization aborts produce 503 if bounded retry is exhausted. Lock timeouts produce 503 immediately. Other storage failures produce sanitized 500 responses. A client disconnected near commit can inspect authorized history. It cannot infer rollback from a missing response.

Reads use a repeatable-read snapshot and show only completed transfers. The route's account anchors the direction in account history. Both participants may read a transfer. Reads mask either account ID if the viewer does not own it and return the reference only to the initiator. Account history is ordered by descending completion timestamp and UUID. Bounded offset pagination keeps queries and the contract simple. Concurrent commits between requests may shift offsets.


## Problem codes

The problem type uses the prefix `urn:finops:problem:`. Invalid JSON or wire values return `invalid-request` with 400. Missing or invalid authentication returns `authentication-required` with 401. A valid token with the wrong scope or an invalid customer subject returns `access-denied` with 403. Hidden resources use `source-not-found`, `transfer-not-found`, or `account-not-found` with 404. Conflict codes use 409. Business rejections use 422 with `invalid-amount`, `same-account`, `source-ineligible`, `destination-unavailable`, `currency-mismatch`, `insufficient-funds`, or `balance-limit`. A known abort returns `transaction-unavailable` with 503. Unexpected storage errors return `internal-error` with 500.

## Phase 3.6 follow-up

[ADR 0011](0011-transfer-idempotent-replay.md) supersedes the original transfer HTTP activation and response replay rules. The business reference and immutable journal linkage remain in force.
