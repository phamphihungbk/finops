# balance-reservations Specification

## Purpose

Protect funds for an outbound payment before provider dispatch while preserving booked Ledger history. Define how competing debits, cancellation, and eventual consumption observe the same durable hold.

## Requirements

### Requirement: An owned payment reserves its full intent amount atomically

FinOps SHALL offer an internal, owner-authorized reserve operation for a `CREATED` payment. A new reservation requires an active source account, matching currency and expected payment version, and sufficient available funds under lock. It SHALL commit one active hold for the exact immutable intent amount and advance the payment to `RESERVED` with one version increment.

#### Scenario: BR-01 An eligible owner reserves the exact amount

- **WHEN** an owner with sufficient available funds reserves an eligible `CREATED` payment
- **THEN** the matching payment and one full-amount hold commit together, with the original intent and provider request ID preserved
- **AND** booked balance, sealed history, provider evidence, and outbox records are unchanged

#### Scenario: BR-02 Ownership fails before replay or state checks

- **WHEN** reserve or cancel is attempted on a missing or unowned payment, including one with a prior successful operation
- **THEN** no payment, hold or replay outcome is disclosed and nothing changes

#### Scenario: BR-03 A new hold fails if the account is inactive

- **WHEN** Account blocking commits before the reserve operation checks eligibility
- **THEN** the new reservation is rejected and the payment, version, and hold records are unchanged

#### Scenario: BR-04 Insufficient funds can be rechecked

- **WHEN** reserve finds insufficient available funds, including a positive request on an account without a Ledger liability
- **THEN** the payment stays `CREATED` at its original version with no hold or booked effect
- **AND** the same payment and version can reserve later if funds become available and eligibility still holds

#### Scenario: BR-05 A state change uses a stale version

- **WHEN** an authorized reserve or cancel would otherwise change state but the expected version differs from the locked version
- **THEN** it is rejected and both records, versions, timestamps, and balances are unchanged

#### Scenario: BR-06 A reservation response is lost

- **WHEN** the owner repeats the reserve command for a payment still in `RESERVED` using its pre-reservation version, including after its account becomes blocked
- **THEN** the committed hold is returned and no row, amount, version, timestamp, or balance is changed

#### Scenario: BR-07 Two matching reserve commands race

- **WHEN** two matching reserve commands for the same payment run concurrently with the same expected version
- **THEN** exactly one hold and one version increment commit and the other command returns the committed hold

#### Scenario: BR-08 Reservation rolls back after a provisional write

- **WHEN** a failure rolls back the transaction between the hold and lifecycle writes or after both writes
- **THEN** an independent transaction sees the original payment and no hold or financial effect from the failed attempt

### Requirement: Pre-submission cancellation releases the hold exactly once

FinOps SHALL allow the owner to cancel a `RESERVED` payment before submission, including on a blocked account. It SHALL commit `CANCELLED` and release the matching hold together, incrementing the payment version once. `CANCELLED` SHALL be terminal. An exact cancel retry SHALL succeed after ownership verification even with a stale expected version.

#### Scenario: BR-09 The owner cancels an active reservation

- **WHEN** an owner cancels a `RESERVED` payment with its current version, including with a blocked source account
- **THEN** the payment becomes `CANCELLED` and its hold becomes released in the same commit
- **AND** available funds reflect the release, booked funds are unchanged, and any Account block remains in force

#### Scenario: BR-10 Cancellation is repeated

- **WHEN** the owner repeats a committed cancellation using the pre-cancellation version, sequentially or concurrently
- **THEN** the request succeeds without a second change to lifecycle, payment version, timestamps, hold, or funds

#### Scenario: BR-11 A cancelled payment receives a delayed reserve request

- **WHEN** the owner retries reserve on a `CANCELLED` payment with any expected version
- **THEN** the request is rejected and the released hold stays released
- **AND** a later reservation requires a new payment intent

#### Scenario: BR-12 Cancellation targets a payment outside the pre-submission window

- **WHEN** the owner requests cancellation of a `CREATED` or `SUBMISSION_STARTED` payment
- **THEN** the operation is rejected without changing lifecycle, hold state, or funds

#### Scenario: BR-13 A provider outcome remains unresolved

- **WHEN** elapsed time passes or a submitted payment has pending, ambiguous, or temporarily unavailable provider status
- **THEN** its hold stays active and availability continues to exclude the held amount
- **AND** recording terminal evidence alone does not release or consume a hold in this phase

#### Scenario: BR-14 Cancellation rolls back after a provisional release

- **WHEN** the cancellation transaction fails after a provisional release or lifecycle write
- **THEN** an independent transaction sees the original `RESERVED` payment, active hold, version, and available balance

### Requirement: Ledger makes all competing debits respect active holds

Ledger SHALL derive available funds from booked balance less the exact sum of active holds in the same committed view. Reserve, transfers, reversals, and eligibility changes SHALL serialize on their shared financial locks. A debit SHALL use current available funds, and a recipient overflow check SHALL use booked balance.

#### Scenario: BR-15 An owner reads booked and available funds

- **WHEN** the owner reads a balance with active and released holds
- **THEN** the response uses one consistent view, subtracts only active holds, and retains the existing booked value and response fields
- **AND** an owned account without a liability or holds returns zero booked and zero available

#### Scenario: BR-16 Distinct payments compete for the same funds

- **WHEN** two payments contend for one source balance and their sum exceeds its available funds
- **THEN** only the first eligible reservation in the locked order succeeds and the other sees the updated hold total

#### Scenario: BR-17 A hold races an internal transfer

- **WHEN** a new hold and a new debit transfer contend for funds that cannot cover both
- **THEN** the first eligible committed operation wins in either order and the other reports insufficient funds without a durable partial effect

#### Scenario: BR-18 A hold races a transfer reversal

- **WHEN** a reservation and a new reversal debit compete for the original recipient's funds that cannot cover both
- **THEN** the first eligible committed operation wins in either order and the other reports insufficient funds without a durable partial effect

#### Scenario: BR-19 Funds are exactly sufficient or the credit is out of range

- **WHEN** a debit equals the exact available funds
- **THEN** the funds check allows it if all other conditions hold and no availability becomes negative
- **AND** a recipient credit above the booked Money range is still rejected, even if active holds reduce that recipient's available amount

### Requirement: PostgreSQL enforces hold and payment integrity

PostgreSQL SHALL reject a committed payment lifecycle and hold pair with a missing, mismatched, orphaned, or incompatible hold. The hold SHALL match the immutable payment and source liability in identity, currency, and amount. The ordinary runtime role SHALL be unable to mutate hold or payment rows directly. A permitted debit SHALL preserve booked funds covering all remaining active holds.

#### Scenario: BR-20 The runtime attempts direct hold or payment writes

- **WHEN** the ordinary runtime role attempts to insert, update, delete, or truncate holds directly or directly changes a payment row
- **THEN** PostgreSQL denies those mutations and guarded commands remain available to that role

#### Scenario: BR-21 An inconsistent payment and hold would commit through SQL

- **WHEN** SQL assembles a missing, orphaned, duplicate, or mismatched hold, or a cancelled payment with an active hold
- **THEN** PostgreSQL rejects the transaction and preserves both records and funds

#### Scenario: BR-22 A permitted SQL writer bypasses the Kotlin funds check

- **WHEN** otherwise valid SQL attempts to seal a customer debit that would leave booked funds below active holds, including after a concurrent hold commits
- **THEN** PostgreSQL rejects the debit and the journal, postings, projections, and associated business records do not commit

### Requirement: Hold consumption and a matching booked debit commit together

A hold SHALL become consumed only with the exact matching sealed debit for the same payment, source, currency, and amount in one atomic settlement effect. The hold and journal linkage SHALL prevent repeated consumption or reuse of the debit. Phase 5.2 SHALL verify this boundary with a PostgreSQL fixture.

#### Scenario: BR-23 A test settlement consumes its matching hold

- **WHEN** the fixture consumes the hold and seals its matching balanced journal in a single transaction
- **THEN** booked funds and active holds both decrease by the held amount, available funds are unchanged by consumption, and the committed link is unique

#### Scenario: BR-24 A fixture attempts unmatched or repeated consumption

- **WHEN** a fixture attempts consumption without a matching sealed debit, with wrong payment, source, currency, or amount, or by reusing the debit or consumed hold
- **THEN** no additional consumption or posting commits and the previous durable result is preserved

#### Scenario: BR-25 A matching consumption attempt rolls back or races a debit

- **WHEN** consumption rolls back after a provisional write or competes with an ordinary debit against the same source
- **THEN** rollback preserves the original booked amount and active hold, or committed outcomes match a serialized order
- **AND** no competing debit observes the hold's release without its booked debit

### Requirement: Reservation commands retry only after a confirmed database abort

Reserve and cancel SHALL attempt at most three transactions. Automatic retry SHALL require a PostgreSQL deadlock or serialization failure and confirmed rollback of the prior transaction. Each attempt SHALL use the original command and reevaluate committed state in a fresh transaction. An unknown commit outcome SHALL be surfaced without an automatic retry.

#### Scenario: BR-26 A recognized abort clears within the retry budget

- **WHEN** reserve or cancel encounters a deadlock or serialization abort and the previous attempt fully rolls back
- **THEN** a fresh transaction starts only after rollback and resource cleanup and reevaluates ownership, expected version, lifecycle, and applicable funds

#### Scenario: BR-27 The retry budget is exhausted or a failure is ineligible

- **WHEN** the third attempt aborts, a non-retryable error occurs, rollback is unconfirmed, or the commit outcome is unknown
- **THEN** there is no further automatic attempt and the actual failure or uncertainty is surfaced

### Requirement: Hold activation follows a coordinated deployment

FinOps SHALL pause financial writes and drain in-flight transactions before applying the migration and grants. Reservation traffic SHALL become eligible only after all serving instances are hold-aware. Phase 5.2 SHALL expose reserve and cancel only as internal owner-authorized operations.

#### Scenario: BR-28 An existing deployment upgrades before the first hold

- **WHEN** writes are drained, the schema and grants are applied, and all serving instances are upgraded
- **THEN** previous payment intent, journal, projection, transfer, reversal, and outbox history remain intact
- **AND** no reservation is authorized during the deployment window and balance readers agree once traffic resumes

#### Scenario: BR-29 Later payment interfaces remain unexposed

- **WHEN** the Phase 5.2 runtime starts with ordinary application grants
- **THEN** there are no Payment HTTP routes or production paths to dispatch, consume a hold, or release a submitted payment
