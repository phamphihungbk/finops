# transfer-reversals Specification

## Purpose

Correct a completed internal transfer with one auditable compensating journal while preserving original history and preventing overdrafts and duplicate effects.

## Requirements

### Requirement: Reversal submission requires an authorized admin

The reversal endpoint SHALL have its own opt-in, enabled in the test profile and disabled by default elsewhere. Submission and replay SHALL require current `accounts:admin` authority and an authenticated admin identity. Submission SHALL require exactly one UUID idempotency key and a free-text reason of 1–250 characters after trimming.

#### Scenario: An environment enables ordinary transfers alone

- **WHEN** an admin submits a reversal with the reversal opt-in disabled
- **THEN** the route denies the request without a financial effect

#### Scenario: The caller lacks the required identity or authority

- **WHEN** an unauthenticated caller, a customer without admin scope, or a token without a usable admin identity attempts submission or replay on the enabled route
- **THEN** the request is denied without exposing a stored result or changing financial state

#### Scenario: An authorized admin submits invalid input

- **WHEN** the key is missing, malformed, or repeated, or the reason is missing, blank after trimming, or more than 250 characters after trimming
- **THEN** the API returns `400` without starting a reversal transaction

### Requirement: A new reversal requires current eligibility

A new reversal SHALL target a completed internal transfer. Both accounts SHALL be active. Eligibility SHALL be evaluated after both account locks are acquired and strictly before seven elapsed days from the original transfer's recorded completion time.

#### Scenario: The original transfer does not exist

- **WHEN** an authorized admin submits a new reversal for an unknown original transfer
- **THEN** the service reports that the transfer was not found and posts nothing

#### Scenario: A participant is blocked

- **WHEN** either account is blocked when checked under lock, including after a concurrent block commits before validation
- **THEN** the reversal is rejected with no financial effect

#### Scenario: The deadline passes while the request waits for locks

- **WHEN** a request starts before the deadline but eligibility is checked at or after the deadline
- **THEN** the reversal is rejected as expired with no financial effect

### Requirement: A reversal appends one atomic inverse effect

FinOps SHALL commit at most one reversal per original transfer. It SHALL append a sealed journal with exactly the original accounts, currency, and amounts and opposite posting directions. The original records SHALL remain immutable. The new journal, projections, and reversal record with original link, admin identity, trimmed reason, and timestamp SHALL commit together.

#### Scenario: An eligible transfer is fully reversed

- **WHEN** an authorized admin reverses an eligible transfer with sufficient funds and enough balance capacity
- **THEN** the original recipient is debited and the original sender is credited the full original amount, and the reversal is linked to the original
- **AND** both projections match the sum of sealed history and the original transfer and journal remain intact

#### Scenario: Two admins race to reverse the same transfer

- **WHEN** eligible admins submit different requests for the same original concurrently
- **THEN** exactly one inverse journal and reversal commit and the other request receives `already-reversed`

#### Scenario: An attempt fails after the journal is sealed

- **WHEN** a failure rolls back the transaction after the reversal journal is sealed
- **THEN** no reversal record, replay binding, journal, posting, or balance effect from that attempt is visible

### Requirement: Reversals respect current funds and balance bounds

FinOps SHALL check the original recipient's available funds and the original sender's balance capacity under the balance locks. A rejection SHALL post nothing and leave the transfer eligible for manual retry within the original window if its other eligibility conditions hold.

#### Scenario: The recipient has spent the funds

- **WHEN** the original recipient has insufficient available funds in the serialized order of financial operations
- **THEN** the reversal is rejected for insufficient funds without consuming the reversal or binding the key

#### Scenario: Funds recover within the original window

- **WHEN** an admin manually retries after an insufficient-funds rejection and both accounts and balances now satisfy the requirements before the deadline
- **THEN** the service rechecks funds and commits one reversal, including when the admin reuses the unbound key

#### Scenario: The credit would exceed the balance limit

- **WHEN** the reversal credit would put the original sender's booked balance beyond the supported range
- **THEN** the service rejects the reversal without changing either balance

### Requirement: A committed reversal is replayable by the original admin

A committed reversal SHALL bind the request key in the initiating admin's reversal scope. An authorized match on admin, key, original transfer, and trimmed reason SHALL replay the committed success. A changed request under a bound key SHALL return `idempotency-key-mismatch`. A new key for an already reversed transfer SHALL return `already-reversed`. Neither conflict SHALL create a binding or a financial effect.

#### Scenario: A successful response is lost

- **WHEN** the same authorized admin resubmits using the same key, original transfer, and reason after trimming, including after expiry or an account block
- **THEN** the API returns the original success result with a replay indicator and posts nothing further

#### Scenario: Identical requests are concurrent

- **WHEN** the same admin submits matching reversal requests concurrently and one commits
- **THEN** the other receives the committed result as a replay, with one financial effect in total

#### Scenario: A committed key is reused for different content

- **WHEN** an authorized admin reuses their committed reversal key with another transfer or a different trimmed reason
- **THEN** the API returns `409 idempotency-key-mismatch` without returning the stored success

#### Scenario: A different admin submits against the reversed transfer

- **WHEN** another admin requests a reversal of the already reversed transfer, even with the same literal key
- **THEN** the API returns `409 already-reversed` without disclosing the initiating admin's audit details

### Requirement: Participants can see the reversal on the original transfer

Existing transfer detail and history views SHALL show both participants that the transfer was reversed and when. Existing access and redaction rules SHALL apply. The admin identity and reason SHALL be kept in the operator audit record.

#### Scenario: Either participant views the original transfer

- **WHEN** the sender or recipient views detail or history after a reversal commits
- **THEN** the original transfer shows the committed reversal timestamp without exposing the admin identity or reason

#### Scenario: The original transfer creation request is replayed

- **WHEN** the original sender replays the creation request after the transfer is reversed
- **THEN** creation replay returns its original response fields and values, with the current reversal information available through detail and history
