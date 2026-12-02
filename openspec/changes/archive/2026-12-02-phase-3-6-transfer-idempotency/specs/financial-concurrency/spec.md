# Financial concurrency delta

## MODIFIED Requirements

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
