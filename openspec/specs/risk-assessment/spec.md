# Risk Assessment Specification

## Purpose

Admit new transfers and outbound payment reservations under verified operation-specific approvals and shared limits. Preserve existing replay and financial-effect authority while making usage durable and auditable.

## Requirements

### Requirement: New authorizations share a per-currency risk policy

FinOps SHALL apply the effective per-transaction and daily caps for the currency. Daily usage SHALL be shared by both covered operation types across accounts owned by the initiating customer. The limits SHALL use exact positive minor-unit amounts.

#### Scenario: RA-01 A new transfer is admitted

- **WHEN** an eligible customer's new transfer has a verified approval and fits both caps
- **THEN** the transfer commits one charge for its exact full amount with its existing financial and outbox effects

#### Scenario: RA-02 A new outbound reservation is admitted

- **WHEN** a new eligible reservation has verified approval, available funds, and room under both caps
- **THEN** Payment reaches `RESERVED` and the hold and one full-amount charge commit together

#### Scenario: RA-03 Both paths consume one customer budget across accounts

- **WHEN** a customer transfers from one account and reserves from another in the same currency and UTC day
- **THEN** both charges count against one daily budget
- **AND** different customers and currencies have independent usage

#### Scenario: RA-04 A charge reaches an exact cap

- **WHEN** an otherwise eligible amount equals the per-transaction cap or brings known daily usage exactly to the daily cap
- **THEN** the cap check allows the charge

#### Scenario: RA-05 A charge exceeds a cap or cannot fit the supported range

- **WHEN** the amount exceeds the per-transaction cap or would take daily usage above its cap
- **THEN** authorization is rejected without a charge or partial effect
- **AND** arithmetic near the supported maximum cannot wrap or admit excess usage

#### Scenario: RA-06 No currency policy is effective

- **WHEN** new authorization requires a policy for a currency and none is effective
- **THEN** the authorization fails closed and leaves usage and financial records unchanged

### Requirement: Charges record gross committed authorization

FinOps SHALL charge only the first committed authorization. Cancellation, confirmed provider rejection, and reversal SHALL retain the original daily charge. Later payment submission, settlement, and recovery SHALL leave usage unchanged. Rejected and rolled-back attempts SHALL spend zero.

#### Scenario: RA-07 A provisional charge is rolled back

- **WHEN** a failure follows provisional financial or charge writes before commit
- **THEN** the operation, charge, counter increment, and any provisional replay or outbox data roll back together

#### Scenario: RA-08 A request cannot be authorized

- **WHEN** locked eligibility or funds checks reject the request
- **THEN** usage is unchanged and the rejected attempt creates no success replay record

#### Scenario: RA-09 A reserved payment is cancelled or later rejected

- **WHEN** the owner cancels a reservation or confirmed provider rejection releases its hold
- **THEN** available funds reflect the release under existing rules
- **AND** the original daily charge remains on its original day

#### Scenario: RA-10 An admitted transfer or settled payment is reversed

- **WHEN** a guarded full reversal commits, including on a later day
- **THEN** the original charge remains and the reversal creates no charge or usage adjustment

#### Scenario: RA-11 A reserved payment advances through execution or recovery

- **WHEN** submission, evidence recording, settlement, or recovery proceeds for a payment that was already reserved
- **THEN** its admission charge remains the only charge
- **AND** provider uncertainty retains the hold under the existing Payment guard

### Requirement: PostgreSQL serializes admission and assigns the UTC budget day

Both write paths SHALL acquire the customer-and-currency budget lock last in the financial lock order. PostgreSQL SHALL then sample one admission time and derive its UTC calendar day. The transaction SHALL acquire no further Account, Ledger balance, or Payment locks after acquiring the budget lock.

#### Scenario: RA-12 A request waits across midnight

- **WHEN** a request obtains its final budget lock at or after UTC midnight
- **THEN** its admission check and charge use the new UTC day

#### Scenario: RA-13 Commit happens after the sampled day ends

- **WHEN** admission time is sampled before UTC midnight and the transaction commits after midnight
- **THEN** the charge retains its sampled timestamp and original UTC day

#### Scenario: RA-14 Transfer and reservation compete for remaining capacity

- **WHEN** concurrent requests from the same customer each fit alone but cannot both fit under the shared cap
- **THEN** only an admissible amount commits
- **AND** the aggregate charges and counter agree regardless of which path wins

#### Scenario: RA-15 First use or parallel increments race

- **WHEN** concurrent requests initialize or increment the same budget
- **THEN** the committed counter equals the sum of immutable charges without lost increments

#### Scenario: RA-16 The lock order is shared with financial operations

- **WHEN** a transfer or reservation contends with other admissions or existing financial writers
- **THEN** it retains the existing Account, Ledger balance, and applicable Payment lock order
- **AND** after the budget lock, it requests no additional locks on those financial rows

### Requirement: The simulator issues authenticated exact-command decisions

FinOps SHALL obtain a versioned decision from a separate authenticated HTTP risk simulator for new activity. The simulator SHALL use deterministic synthetic rules. Its authenticated envelope SHALL bind the decision ID, outcome, issue time, expiry, key ID, and the exact operation through a versioned command fingerprint.

#### Scenario: RA-17 The authenticated simulator evaluates a valid command

- **WHEN** a valid authenticated request reaches the simulator
- **THEN** the simulator evaluates its synthetic rules and returns an authenticated `ALLOW` or `DENY` decision
- **AND** the request carries bound terms without sending raw beneficiary details

#### Scenario: RA-18 The simulator receives unauthorized or malformed input

- **WHEN** the caller lacks authorization or submits invalid input
- **THEN** the simulator rejects the request without issuing a usable approval

#### Scenario: RA-19 A command changes after approval

- **WHEN** the actor, operation kind, amount, currency, source, destination, beneficiary, or applicable command identity changes
- **THEN** PostgreSQL recomputes the fingerprint from authoritative authorization inputs and rejects the mismatched approval

#### Scenario: RA-20 An envelope is tampered with or its time interval is invalid

- **WHEN** a tag or authenticated claim is altered, its envelope version is unsupported, or its issue or expiry violates the approved time bounds
- **THEN** PostgreSQL refuses the charge

#### Scenario: RA-21 Admission reaches the approval expiry instant

- **WHEN** admission time is at or after approval expiry
- **THEN** the approval cannot authorize the charge
- **AND** its use before expiry still requires a valid key and exact command match

### Requirement: Verification keys are restricted and support rotation

PostgreSQL SHALL verify HMAC-SHA-256 using restricted verification keys. The simulator and the restricted PostgreSQL verifier SHALL share signing material. The runtime and policy-admin role SHALL have no access to it. Planned rotation SHALL allow overlapping valid keys and revocation SHALL immediately exclude a key from subsequent admissions.

#### Scenario: RA-22 Planned key rotation overlaps validity

- **WHEN** both the old and new keys remain trusted for verification
- **THEN** valid unexpired approvals from either key can authorize a matching new charge

#### Scenario: RA-23 An unknown, retired, or revoked key is presented

- **WHEN** admission uses a key that is unknown or no longer permitted to verify
- **THEN** the approval cannot create a charge or financial effect
- **AND** previously committed charges and authorized replays remain available

#### Scenario: RA-24 Revocation and admission race

- **WHEN** key revocation and an admission using the key execute concurrently
- **THEN** the database orders them so a revocation that takes effect first prevents admission
- **AND** no new admission using that key succeeds after revocation completes

#### Scenario: RA-25 Ordinary roles attempt to access signing material

- **WHEN** the runtime or policy-admin role attempts direct key access or unauthorized verifier administration
- **THEN** PostgreSQL denies access
- **AND** routine diagnostics contain neither signing material nor raw envelopes

### Requirement: Risk failures preserve replay and fail closed for new activity

An authenticated valid denial SHALL return a policy rejection. An unavailable or untrustworthy risk decision SHALL return a distinct retryable risk-unavailable outcome. Risk HTTP SHALL execute outside financial transactions. Authorized exact replay SHALL return the saved result without reauthorization or another charge.

#### Scenario: RA-26 The simulator returns a valid policy denial

- **WHEN** a new request receives a valid matching `DENY` and has no committed exact result
- **THEN** it returns a policy rejection without a charge, hold, posting, or binding for success replay

#### Scenario: RA-27 The simulator is unavailable or its response is unusable

- **WHEN** a new request times out or receives a malformed, mismatched, or unauthenticated decision
- **THEN** it returns retryable risk unavailability without authorizing the operation

#### Scenario: RA-28 A committed exact request is replayed

- **WHEN** the authorized original request is repeated after simulator failure, cap reduction, day rollover, or key revocation
- **THEN** the original result and charge are preserved without contacting the simulator or charging again

#### Scenario: RA-29 An exact result commits during a risk call

- **WHEN** a matching request commits while a duplicate waits on the simulator and that risk check fails or denies
- **THEN** the authorized duplicate receives the committed exact result

#### Scenario: RA-30 A request has an identity conflict or lacks ownership

- **WHEN** the request conflicts with an existing key or business reference, changes bound terms, or lacks authority over its source
- **THEN** it receives the applicable existing rejection
- **AND** it cannot disclose another actor's committed result or spend usage under their identity

#### Scenario: RA-31 Eligibility changes while HTTP is in flight

- **WHEN** a source or destination changes eligibility while a risk decision is outstanding
- **THEN** the HTTP wait holds no financial transaction or locks
- **AND** admission rechecks current eligibility and funds under the existing financial guards

### Requirement: Approval refresh respects the existing retry budget

FinOps SHALL allow at most three database attempts per invocation. A confirmed retryable rollback can reuse an unexpired matching approval. An expired approval consumes an attempt. FinOps SHALL confirm rollback and JDBC cleanup before requesting a fresh approval, and SHALL NOT retry an unknown commit outcome automatically.

#### Scenario: RA-32 A confirmed database abort permits a new attempt

- **WHEN** a recognized deadlock or serialization abort fully rolls back and the approval remains valid
- **THEN** a fresh transaction can reuse that approval and samples admission time again
- **AND** only a committed attempt contributes usage

#### Scenario: RA-33 Approval expires while waiting on database locks

- **WHEN** admission finds expiry after lock acquisition and attempts remain
- **THEN** the attempt rolls back before any refresh request is sent
- **AND** refresh runs outside JDBC after confirmed cleanup

#### Scenario: RA-34 The third database attempt cannot use its approval

- **WHEN** expiry exhausts the three-attempt budget
- **THEN** FinOps returns retryable risk unavailability without starting a fourth attempt or refreshing again

#### Scenario: RA-35 A refreshed check denies or fails

- **WHEN** the simulator rejects a refresh or cannot issue a usable approval
- **THEN** the invocation ends with the corresponding policy-denial or risk-unavailable result

#### Scenario: RA-36 A commit response is lost

- **WHEN** FinOps cannot establish whether a database attempt committed
- **THEN** it surfaces the uncertain outcome and starts no automatic retry
- **AND** an authorized exact replay can discover the original result without a second charge

### Requirement: PostgreSQL protects charge integrity and policy history

Every post-cutover transfer and reservation SHALL commit with exactly one verified matching immutable charge. Charges SHALL uniquely bind their operation and decision IDs and preserve the original terms, budget day, admission time, policy version, and decision and key references. The runtime SHALL have no direct charge or counter write privileges.

#### Scenario: RA-37 A permitted SQL writer omits the charge

- **WHEN** a permitted database path attempts to commit a post-cutover transfer or a new reservation without a verified matching charge
- **THEN** PostgreSQL rejects the whole transaction
- **AND** the existing reciprocal financial guards still apply

#### Scenario: RA-38 A writer attempts to spend an approval twice

- **WHEN** an operation already has a committed charge or the decision ID already authorized a committed charge
- **THEN** PostgreSQL cannot commit a second charge or increment under either identity

#### Scenario: RA-39 The runtime attempts direct usage or charge writes

- **WHEN** the ordinary runtime attempts to insert, update, or delete counters or charges directly
- **THEN** PostgreSQL denies the operation
- **AND** any supported guarded write must verify the approval and actual financial command

#### Scenario: RA-40 An authorized administrator changes a cap live

- **WHEN** a policy administrator changes one currency's limits through its guarded operation
- **THEN** PostgreSQL records the authenticated database actor and a new policy version
- **AND** prior charges preserve their exact original audit fields

#### Scenario: RA-41 Policy updates race with authorization

- **WHEN** a lower cap takes effect before a competing authorization is admitted
- **THEN** the authorization uses the new policy and preserves existing daily usage
- **AND** existing usage already above the new cap prevents additional charges

#### Scenario: RA-42 An unauthorized caller changes policy

- **WHEN** an ordinary runtime or other unauthorized principal tries to change policy
- **THEN** PostgreSQL denies the operation and preserves the effective policy and its history

### Requirement: Phase activation is coordinated and durable

FinOps SHALL pause and drain new transfers and reservations before coordinated activation at a UTC day boundary. PostgreSQL SHALL require the new guard after activation without historical backfill. Operational rollback SHALL pause new authorizations and preserve committed charges, authorized replays, and existing payment recovery paths.

#### Scenario: RA-43 Initial usage starts at the coordinated UTC cutover

- **WHEN** all old authorization writers have been drained and the UTC cutover enables PostgreSQL enforcement
- **THEN** first-day usage begins at zero for historical activity
- **AND** new committed authorizations create charges under the effective policy

#### Scenario: RA-44 Pre-cutover records continue through their existing paths

- **WHEN** an authorized pre-cutover transfer is replayed or a pre-cutover hold proceeds through its existing lifecycle
- **THEN** the operation uses its established rules and gains no retroactive charge

#### Scenario: RA-45 An old writer or application flag attempts to bypass enforcement

- **WHEN** an older code path or disabled application risk flag attempts a new post-cutover authorization
- **THEN** PostgreSQL still requires a valid matching charge

#### Scenario: RA-46 An operational rollback pauses new authorizations

- **WHEN** operations pause new authorizations after activation
- **THEN** enforcement remains active and committed charge history remains intact
- **AND** authorized replay and already-authorized payment recovery can continue under their existing guards
