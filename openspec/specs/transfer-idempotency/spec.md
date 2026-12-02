# transfer-idempotency Specification

## Purpose

Recover the original outcome of a committed internal transfer after a lost response while preserving one financial effect and current caller authorization.

## Requirements

### Requirement: Transfer creation requires one request key

`POST /api/v1/transfers` SHALL require exactly one UUID in the `Idempotency-Key` header and a separate UUID `reference` field in the body. The key SHALL be scoped to the authenticated customer and transfer creation.

#### Scenario: An authorized caller sends an invalid request key

- **WHEN** an authorized caller omits the header, repeats it, or sends a malformed UUID
- **THEN** the API returns `400` before a transfer transaction is opened

#### Scenario: Different customers submit the same key

- **WHEN** two authorized customers independently create transfers from their own accounts using the same key
- **THEN** each request is evaluated independently in its own customer scope

### Requirement: A key binds only to a committed success

The request key, versioned canonical fingerprint, and original success response data SHALL commit on the immutable transfer row with the journal and balance changes. A successful binding SHALL remain replayable for as long as the transfer exists, without a fixed expiration window.

#### Scenario: A client retries after insufficient funds

- **GIVEN** a keyed request was rejected for insufficient funds and the account has since received sufficient funds
- **WHEN** the authorized client retries with the same key and payload
- **THEN** the service rechecks the current funds and commits one transfer if the other eligibility checks pass
- **AND** the response omits the replay header

#### Scenario: A transaction fails after provisional effects

- **WHEN** the transaction rolls back after a provisional key binding or journal seal
- **THEN** the key remains available and no transfer, journal, posting, or balance effect from that attempt is visible

#### Scenario: The retry occurs long after commit

- **WHEN** an authorized caller retries a matching request with its original key while the transfer exists
- **THEN** age alone does not affect replay eligibility

### Requirement: Matching requests replay the original success

An authorized matching request with the original key SHALL receive the original `201 Created`, `Location`, and JSON fields and values, plus `Idempotency-Replayed: true`. The initial success SHALL omit this header. Replay SHALL use committed response data and produce no additional financial effect.

#### Scenario: The original response is lost

- **WHEN** the original transfer commits and the client retries after losing the response
- **THEN** the retry returns the original transfer ID, timestamps, amount string, status, and location
- **AND** the transfer, journal, and balances reflect one financial effect

#### Scenario: Equivalent decimal spellings are canonicalized

- **WHEN** an authorized retry differs only in the decimal spelling of the same exact minor-unit amount
- **THEN** the retry matches the original fingerprint and returns the original success

#### Scenario: Identical authorized requests arrive concurrently

- **WHEN** matching requests use the same key concurrently and one commits
- **THEN** the winning request returns the initial success, the other returns the same committed result as a replay, and one financial effect is recorded

#### Scenario: The account is blocked after commit

- **WHEN** the original source owner retains scope and ownership but an account becomes blocked after the transfer commits
- **THEN** a matching request returns the committed result without checking current funds or debit eligibility

#### Scenario: Authorization fails on replay

- **WHEN** the claimant lacks the required scope or current authorization on the original source account
- **THEN** access is denied without exposing the stored response or another customer's key use

### Requirement: Key and business reference conflicts stay distinct

A different canonical request under a committed key SHALL return `409` for key mismatch. A new key with an already committed business reference in the same customer scope SHALL return `409` for business-reference conflict even when the payload matches. Failed conflicts SHALL produce no new binding or financial effects.

#### Scenario: Concurrent requests use the same key with changed payloads

- **WHEN** two authorized requests use the same key with different transfer fields and one commits first
- **THEN** the other returns the key mismatch problem and leaves no new financial effect

#### Scenario: A client replaces the original key

- **WHEN** an authorized request uses a fresh key with an already committed business reference
- **THEN** it returns the business-reference conflict without replaying the result or binding the fresh key

#### Scenario: A business reference belongs to a pre-upgrade transfer

- **WHEN** an authorized request uses a key with a business reference of a committed transfer created before key support
- **THEN** it returns the business-reference conflict without adding a key to the legacy transfer
