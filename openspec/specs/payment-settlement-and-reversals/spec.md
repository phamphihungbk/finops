# payment-settlement-and-reversals Specification

## Purpose

Apply committed provider outcomes without losing the connection between payment state, holds, and immutable booked effects. Reverse a settled payment only from separately verified provider evidence while preserving the original settlement history.

## Requirements

### Requirement: Trusted internal operations apply committed evidence explicitly

Outcome apply, reversal lookup, and reversal apply SHALL be restricted to trusted internal callers with explicit database execute grants where applicable. Evidence recording SHALL commit separately from financial application. Applying an outcome SHALL use the payment's committed terminal provider evidence.

#### Scenario: PS-01 Caller lacks authority

- **WHEN** an unauthorized caller attempts an apply or lookup, including a retry of an existing result
- **THEN** the attempt discloses no stored result, performs no provider lookup, and changes no state
- **AND** Phase 5.4 exposes no customer or admin HTTP route for these operations

#### Scenario: PS-02 Confirmed evidence commits before application

- **WHEN** a terminal snapshot is recorded and FinOps stops before explicit apply
- **THEN** the evidence remains stored, the payment stays `SUBMISSION_STARTED`, and the matching hold stays active without a journal
- **AND** a later authorized invocation can apply the evidence without provider I/O

#### Scenario: PS-03 Evidence is pending absent or ambiguous

- **WHEN** an authorized apply is requested without matching confirmed terminal evidence, including pending and ambiguous outcomes
- **THEN** application is rejected and the payment, hold, and Ledger are unchanged

### Requirement: Applying success consumes the full hold and books a settlement

FinOps SHALL apply exact confirmed EUR success as one `PAYMENT_SETTLEMENT` journal that debits the original customer liability and credits existing EUR simulation cash. The same commit SHALL mark the payment `SETTLED`, consume the exact hold, and save the application result.

#### Scenario: PS-04 Exact success settles in one commit

- **WHEN** a trusted caller applies matching confirmed success with the current version and an active full-amount hold
- **THEN** exactly one full debit and one equal credit seal together with `SETTLED`, the consumed hold, and the saved result
- **AND** the consumed hold points to that journal, provider evidence is unchanged, and availability excludes all other active holds

#### Scenario: PS-05 Settlement targets a mismatched intent or hold

- **WHEN** the provider amount or currency, evidence identity, or hold terms fail to match the immutable intent
- **THEN** the full hold remains active and no settlement or Ledger effect commits

#### Scenario: PS-06 Success applies after the source account is blocked

- **WHEN** the account has been blocked since submission began and the matching success is applied
- **THEN** settlement commits and the Account block remains in place

#### Scenario: PS-07 Provisional settlement rolls back

- **WHEN** an attempt fails after consuming the hold or sealing the journal and before commit
- **THEN** an independent transaction sees the original payment, active hold, provider evidence, journal history, and booked projection
- **AND** a later authorized apply can still use the stored evidence

#### Scenario: PS-08 Settlement competes with an ordinary debit

- **WHEN** settlement and an ordinary debit contend for the same source
- **THEN** the committed balances match a permitted serialized order, and the ordinary debit never sees the hold disappear before the booked settlement

### Requirement: Applying confirmed rejection releases the hold without posting

FinOps SHALL apply matching confirmed rejection by releasing the hold, marking the payment `REJECTED`, and saving the result in one commit. No journal SHALL be created. An Account block SHALL remain in place and SHALL NOT prevent that release.

#### Scenario: PS-09 Confirmed rejection releases the full hold

- **WHEN** a trusted caller applies recorded confirmed rejection with the current version
- **THEN** the hold becomes released and the payment becomes `REJECTED` in the same commit, including for a blocked account
- **AND** booked balances and journal history remain unchanged and any block stays in force

#### Scenario: PS-10 Rejection rolls back after a provisional release

- **WHEN** a failure aborts rejection application after the hold or Payment write
- **THEN** the payment, original active hold, evidence, and financial state remain as before the attempt

### Requirement: Outcome application deduplicates before checking version

After authorization, exact outcome apply retries SHALL return the saved result even with a stale expected version. A first application SHALL require the current version under lock and the exact terminal evidence identity. A mismatch SHALL leave committed results unchanged.

#### Scenario: PS-11 An exact retry follows a lost result

- **WHEN** an authorized caller repeats a committed success or rejection, including after a later reversal of that settlement
- **THEN** it receives the original settlement journal ID or release result with no new mutation or version increment

#### Scenario: PS-12 A new application has a version or evidence conflict

- **WHEN** a first apply carries a stale version, or an apply identifies a different provider request or terminal revision
- **THEN** the request is rejected without creating or changing an application result

#### Scenario: PS-13 Matching outcome commands race

- **WHEN** two matching outcome commands race on the same payment
- **THEN** exactly one financial state change commits and the other authorized caller receives the same saved result

### Requirement: Reversal confirmation is authenticated pinned and immutable

FinOps SHALL explicitly read a reversal confirmation from the authenticated original pinned simulator for an already settled payment. The confirmation SHALL identify its own globally unique reversal UUID, the original provider request, and the exact settled amount and currency. FinOps SHALL permanently bind the first verified confirmation to that payment.

#### Scenario: PS-14 An authenticated pinned lookup returns matching confirmation

- **WHEN** an authorized lookup on an already settled payment returns valid confirmation from the original instance
- **THEN** the confirmation commits as a separate immutable record and the payment stays `SETTLED` until apply
- **AND** no financial transaction or financial lock spans the HTTP request

#### Scenario: PS-15 The pin or response cannot be trusted

- **WHEN** the pinned simulator is gone, the simulator rejects authentication, or the response is absent, invalid, or mismatches the original provider request or settled terms
- **THEN** no new confirmation is recorded and the payment and financial history are unchanged
- **AND** lookup does not adopt a replacement instance

#### Scenario: PS-16 Reversal is requested before settlement

- **WHEN** reversal lookup or apply is requested for a payment that has never settled
- **THEN** it is rejected and no reversal confirmation or financial effect is committed

#### Scenario: PS-17 An exact confirmation repeats

- **WHEN** the same verified confirmation is recorded again for the same settled payment
- **THEN** the saved confirmation is returned without changing its identity or fields, including after application

#### Scenario: PS-18 Reversal identity or details conflict

- **WHEN** a reversal UUID is reused for another payment, or a later response changes the UUID or details for a payment with an already recorded confirmation
- **THEN** FinOps rejects the conflict and preserves the original binding and financial state

#### Scenario: PS-19 The normal simulator receives a reversal request

- **WHEN** a caller uses the new reversal surface on the normal simulator
- **THEN** only authenticated read-only lookup is exposed, and the pin is checked before reading provider state
- **AND** advancement and confirmation generation remain available only in the test harness

### Requirement: Reversal applies once through an exact inverse journal

An authorized reversal apply SHALL use the stored confirmation and require the current version for its first financial effect. It SHALL append an exact inverse `PAYMENT_REVERSAL` journal, save one immutable reversal record per payment, and move it to terminal `REVERSED`. The original settlement, success evidence, and consumed hold SHALL remain intact.

#### Scenario: PS-20 Matching confirmation reverses settled postings

- **WHEN** a trusted caller applies the stored confirmation for a settled payment with the current version
- **THEN** one inverse journal debits EUR simulation cash and credits the original customer liability for the full amount
- **AND** the reversal record and `REVERSED` commit together while the original entries and consumed hold remain intact

#### Scenario: PS-21 Reversal credits a blocked source account

- **WHEN** the original source account is blocked and the confirmed reversal is otherwise applicable
- **THEN** the reversal credit commits and the Account block stays in place

#### Scenario: PS-22 Either reversal balance would be outside its range

- **WHEN** the inverse journal would move the customer liability or simulation cash outside the supported balance range
- **THEN** the entire apply transaction rolls back, the payment stays `SETTLED`, and the confirmation remains available for a later authorized retry

#### Scenario: PS-23 Reversal apply repeats or races

- **WHEN** matching authorized reversal commands repeat or race, including with a stale expected version after the first commit
- **THEN** all matching retries return the saved result and exactly one inverse journal exists

#### Scenario: PS-24 First reversal apply has stale version or conflicting identity

- **WHEN** a first reversal apply has a stale version, lacks matching confirmation, or a request identifies a conflicting reversal UUID
- **THEN** no reversal journal, new record, or lifecycle change commits

#### Scenario: PS-25 Reversal rolls back after provisional changes

- **WHEN** an apply attempt aborts between the provisional reversal record, journal, and lifecycle writes
- **THEN** the payment remains settled with the original history and recorded confirmation, and no provisional reversal effect is visible

### Requirement: PostgreSQL enforces reciprocal financial links

PostgreSQL SHALL reject any commit that links `SETTLED`, `REJECTED`, or `REVERSED` to inconsistent evidence, hold state, or journals. Settlement and reversal journals SHALL reference their valid effects, and valid effects SHALL reference their exact sealed journals where required. These rules SHALL hold for permitted SQL writes.

#### Scenario: PS-26 A SQL settlement or rejection is invalid or incomplete

- **WHEN** SQL tries to commit settlement with missing or nonmatching evidence, hold, or journal legs, or rejection without confirmed rejection and the matching released hold
- **THEN** PostgreSQL rejects the commit and preserves Payment, holds, history, and booked projections
- **AND** a rejection cannot be backed by a settlement journal

#### Scenario: PS-27 A SQL reversal is invalid or incomplete

- **WHEN** SQL attempts a reversal with mismatching or missing confirmation, wrong inverse postings, a reused journal, or an incompatible payment or hold state
- **THEN** PostgreSQL rejects the transaction and preserves the original settlement and booked state

#### Scenario: PS-28 Permitted SQL assembles an orphan journal

- **WHEN** a caller with journal assembly and seal permission omits the corresponding valid Payment effect for either new journal classification
- **THEN** PostgreSQL rejects the orphan journal and its postings and projected effects do not commit

#### Scenario: PS-29 Runtime directly mutates financial or provider records

- **WHEN** the ordinary role attempts to mutate Payment, holds, confirmation, application, or reversal rows without using a permitted guarded operation
- **THEN** PostgreSQL denies the mutation

### Requirement: Both apply operations retry only after confirmed rollback

Both apply operations SHALL use at most three attempts. Only a PostgreSQL deadlock or serialization failure with confirmed rollback and completed JDBC cleanup SHALL permit a fresh transaction. FinOps SHALL surface unknown commit outcomes and SHALL NOT automatically retry them.

#### Scenario: PS-30 A retryable abort is confirmed

- **WHEN** an apply attempt hits a deadlock or serialization failure and rollback and cleanup complete
- **THEN** the next attempt begins in a distinct transaction and rechecks committed evidence, version, balances, and any saved result

#### Scenario: PS-31 Apply fails outside the retry policy

- **WHEN** an apply reaches its attempt limit, has a non-retryable failure, or has an unconfirmed rollback or commit outcome
- **THEN** no extra attempt starts and the failure or uncertainty is surfaced
- **AND** a later exact authorized request can discover any committed result

### Requirement: Payment apply activates after coordinated upgrade

FinOps SHALL keep both apply operations disabled until all serving instances understand the new journal classifications. The upgrade SHALL preserve existing provider evidence, holds, and financial history. Phase 5.4 SHALL leave automated recovery to a later phase.

#### Scenario: PS-32 Existing terminal evidence is present at upgrade

- **WHEN** the migration is applied to a V15 database with active holds and recorded terminal evidence
- **THEN** the stored evidence, holds, payment lifecycle, journal history, and balances remain unchanged
- **AND** a trusted caller can apply the outcome explicitly after activation

#### Scenario: PS-33 Apply is disabled for deployment or rollback

- **WHEN** the activation gate is off during rollout or rollback
- **THEN** new outcome and reversal applications produce no financial change
- **AND** any committed posting remains readable through compatible instances and no recovery worker dispatches an apply
