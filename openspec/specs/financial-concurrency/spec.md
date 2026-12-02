# financial-concurrency Specification

## Purpose

Coordinate concurrent financial and lifecycle operations so account eligibility and funds checks govern the committed outcome, including transfer recovery after a confirmed database abort.

## Requirements

### Requirement: Concurrent financial operations preserve eligible funds

Financial writers SHALL coordinate with lifecycle changes and other writers so only eligible operations commit, customer balances stay nonnegative, and posted history and projections reflect every committed effect exactly once.

#### Scenario: Two debits compete for the same funds

- **GIVEN** an active account with EUR 100 and two eligible recipients
- **WHEN** two distinct transfers of EUR 80 debit the same account concurrently
- **THEN** exactly one transfer completes, the other reports insufficient funds, and the sender's booked balance is EUR 20
- **AND** each projection matches the independent sum of sealed postings

#### Scenario: Transfers run in opposite directions

- **GIVEN** two eligible and sufficiently funded accounts
- **WHEN** two transfers use those accounts in opposite directions
- **THEN** both effects can commit and their projections preserve total booked value within the currency

#### Scenario: A lifecycle change commits before transfer validation

- **GIVEN** a lifecycle operation holds an account lock and is blocking a participant
- **WHEN** a transfer waits for that account and the lifecycle change commits first
- **THEN** the transfer evaluates the committed blocked state and leaves no financial effect

#### Scenario: Funding competes with a transfer on the same account

- **GIVEN** a funding operation and an internal transfer share a customer account
- **WHEN** both execute concurrently
- **THEN** the transfer uses funds from its serialized position and every successful operation is reflected exactly once in the projections

### Requirement: Transfers recover from confirmed PostgreSQL aborts

An internal transfer SHALL retry the entire transaction after a confirmed deadlock or serialization abort, up to three total attempts. Every retry SHALL recheck committed state using the original command and operation reference. Other failures SHALL follow the existing error contract without automatic retry.

#### Scenario: A transient abort clears before the retry budget expires

- **WHEN** a confirmed deadlock or serialization abort rolls back the first transfer attempt and a later attempt can commit
- **THEN** a fresh transaction reads current state and commits one completed transfer, one balanced journal, and both projections

#### Scenario: Business eligibility changes before retry

- **WHEN** the transaction aborts and another operation blocks an account or consumes the required funds before retry
- **THEN** the retried transfer returns the current business rejection without posting

#### Scenario: All three attempts abort

- **WHEN** three consecutive attempts fail with a retryable database abort
- **THEN** the transfer reports temporary unavailability and leaves no committed transfer, journal, posting, or projection change from those attempts

#### Scenario: Abort status is outside the retry policy

- **WHEN** a transfer receives a lock timeout, constraint violation, or connection loss, or returns an expected business rejection
- **THEN** the transfer performs no automatic retry
- **AND** a failure with uncertain commit outcome is surfaced without claiming the operation rolled back

#### Scenario: A retry races with a second submission

- **WHEN** a retried transfer races with another submission by the same actor using the same operation reference
- **THEN** at most one financial effect commits
- **AND** the other submission receives the original result for a matching key and payload, a key mismatch for a changed payload under the committed key, or a business-reference conflict under a new key

### Requirement: Transfer HTTP activation stays gated

FinOps SHALL keep transfer HTTP routes gated until authorization, atomic posting, concurrency limits, and idempotent replay have been verified. After verification, the routes SHALL be available to authorized callers in environments that explicitly enable them and in the test profile.

#### Scenario: A customer submits a transfer under the local profile

- **WHEN** a customer with a valid token calls a transfer route under the local profile while activation is disabled
- **THEN** the security rules deny access to that route

#### Scenario: A customer submits a transfer after activation

- **WHEN** a customer with a valid token and customer scope calls an explicitly enabled transfer route after verification
- **THEN** the route applies the transfer contract, including source ownership checks and the creation key requirement

#### Scenario: An enabled route receives an unauthorized request

- **WHEN** the transfer routes are enabled and a caller lacks valid authentication, the customer scope, or the required ownership
- **THEN** it receives the applicable authentication, access, or resource denial and no stored result or financial effect
