# Architecture workflows

These views describe implemented behavior through Phase 5.1. See the [architecture overview](architecture.md) for runtime boundaries, module dependencies, and database relationships.

## Synthetic funding

This trace shows a standalone call to the trusted Ledger service. The Account lock and journal reference claim precede provisioning. Sealing the journal applies signed deltas to the cash asset and customer liability within the same transaction.

```mermaid
sequenceDiagram
    participant Caller as Trusted caller
    participant Ledger as Ledger
    participant Account as Account API
    participant DB as PostgreSQL

    Caller->>Ledger: Fund account
    Ledger->>DB: Begin Read Committed transaction
    opt Amount is positive
        Ledger->>Account: Lock Account and read eligibility
        Account->>DB: Lock Account row
    end
    alt Eligible and currency matches
        Ledger->>DB: Claim journal source and reference
        alt Reference claimed
            Ledger->>DB: Provision liability, write both lines
            Ledger->>DB: Seal journal and apply projections
            Ledger->>DB: Commit
            Ledger-->>Caller: Posted
        else Duplicate reference
            Ledger->>DB: End transaction
            Ledger-->>Caller: Duplicate reference
        end
    else Ineligible account or invalid request
        Ledger->>DB: End transaction
        Ledger-->>Caller: Rejection
    end
```

The positive amount check precedes the Account call. Ledger debits simulation cash and credits the customer liability. A write failure rolls back the journal and projections. See [LedgerService](../src/main/kotlin/com/finops/ledger/LedgerService.kt), [ledger posting ADR](adr/0007-ledger-accounting-and-posting.md), and [funding integration tests](../src/test/kotlin/com/finops/ledger/internal/LedgerFundingIntegrationTest.kt).

## Transfer creation and replay

Transfer locks Accounts in PostgreSQL UUID order and checks source ownership. It stores the expected event ID with the replay binding. A matching replay returns the stored receipt. It skips posting and event recording. A new success commits the replay binding, transfer, sealed journal, updated balances, one completion event, and, after risk cutover, the verified risk charge together.

```mermaid
flowchart TD
    Start["Validate request"] -->|Post-cutover| Preflight["Preflight ownership and replay"]
    Start -->|Before cutover| Begin["Start Read Committed attempt"]
    Preflight -->|New transfer| Risk["Fetch decision outside JDBC"]
    Preflight -->|Exact authorized replay| Replay
    Preflight -->|Conflict or rejection| Reject
    Risk --> Begin
    Begin --> Account["Lock Accounts and check owner"]
    Account --> Decision{"Replay, conflict, or eligible?"}
    Decision -->|Authorized match| Replay["Return stored receipt"]
    Decision -->|Conflict or rejection| Reject["Reject without a new effect"]
    Decision -->|New transfer| Claim["Insert transfer and replay binding"]
    Claim -->|Insert won| Ledger["Check locked available funds and seal journal"]
    Claim -->|Insert collision| Collision["Resolve winning row"]
    Ledger --> Charge["Verify and charge when risk is active"]
    Charge --> Outbox["Append TransferCompleted v1"]
    Outbox --> Commit["Commit financial effect, event, and any charge"]
    Commit --> Success["Return new receipt"]
    Ledger -->|Business rejection| Rollback["Roll back attempt"]
    Charge -->|Final admission rejection| Rollback
    Rollback --> Reject
    Begin -.->|Database abort during attempt or commit| Abort["Exit template and clean up JDBC"]
    Abort --> Retry{"Retry allowed after rollback?"}
    Retry -->|Yes| Begin
    Retry -->|No| Failure["Report storage failure"]
```

The collision path resolves to a replay or conflict. The retry loop sits outside `TransactionTemplate.execute()`. It requires confirmed rollback after a recognized PostgreSQL deadlock, serialization abort, or risk approval expiry, with at most three total attempts. The [shared admission workflow](#shared-risk-admission) shows the out-of-transaction refresh. See [TransferService](../src/main/kotlin/com/finops/transfer/TransferService.kt), [RetryingTransaction](../src/main/kotlin/com/finops/shared/RetryingTransaction.kt), [idempotency ADR](adr/0011-transfer-idempotent-replay.md), and [confirmed-abort regression](../src/test/kotlin/com/finops/transfer/invariants/FinancialInvariantSchedulesTest.kt).

## Transfer reversal

The enabled route requires admin scope and actor identity. The application can resolve a matching replay before posting. For a fresh reversal it locks both Accounts and rechecks collisions and eligibility, including the seven-day deadline from the original completion time. Ledger checks the original recipient’s available funds after active holds and the original sender’s booked balance capacity before posting the exact inverse.

```mermaid
flowchart TD
    Admin["Authorized admin"] --> Begin["Start Read Committed attempt"]
    Begin --> Lookup{"Resolve replay or load original"}
    Lookup -->|Matching replay| Replay["Return original reversal receipt"]
    Lookup -->|Conflict or missing transfer| Reject["Return rejection"]
    Lookup -->|Candidate| Lock["Lock Accounts and recheck collision"]
    Lock -->|Matching replay| Replay
    Lock -->|Conflict| Reject
    Lock -->|Fresh| Eligible{"Active and before deadline?"}
    Eligible -->|No| Reject
    Eligible -->|Yes| Claim["Insert reversal and binding"]
    Claim -->|Insert collision| Collision["Resolve winning reversal"]
    Claim -->|Insert won| Inverse["Lock and check available debit funds and booked credit range"]
    Inverse -->|Eligible| Seal["Seal inverse journal and apply projections"]
    Inverse -->|Rejected| Rollback["Roll back reversal attempt"]
    Rollback --> Reject
    Seal --> Commit["Commit reversal and Ledger effect"]
    Commit --> Receipt["Return reversal receipt"]
```

Both receipts return after the transaction completes. The original transfer and sealed journal remain intact. This path produces no completion event. Reversals use the same confirmed-abort retry policy as transfers. See [TransferReversalService](../src/main/kotlin/com/finops/transfer/internal/TransferReversalService.kt), [reversal ADR](adr/0012-transfer-reversals.md), and [reversal tests](../src/test/kotlin/com/finops/transfer/TransferReversalIntegrationTest.kt).

## Outbox claim lifecycle

Claim and acknowledgment each own a short Read Committed transaction. The claim returns a token and deadline after commit. Acknowledgment checks the token and time after locking the event row.

```mermaid
stateDiagram-v2
    state "Pending" as Pending
    state "Leased" as Leased
    state "Expired lease" as Expired
    state "Acknowledged" as Acknowledged
    state "Parked" as Parked

    [*] --> Pending: Transfer and event commit together
    Pending --> Leased: Claim counts attempt and reserves retry time
    Leased --> Expired: Database time reaches deadline
    Expired --> Leased: Retry deadline also elapsed
    Leased --> Parked: Current worker confirms event-specific failure
    Parked --> Pending: Operator releases and audits
    Leased --> Acknowledged: Current token and unexpired lease
    Leased --> Leased: Mismatched token leaves row unchanged
    Expired --> Expired: Expired acknowledgment leaves row unchanged
    Acknowledged --> Acknowledged: Repeated acknowledgment leaves row unchanged
```

Expiry and retry eligibility both derive from PostgreSQL deadlines. Expiry creates no database write by itself. Acknowledgment records publication time, clears the lease, and retains the event. An acknowledgment at the exact deadline is too late. Claim order prefers recorded time and event ID among available unlocked rows. When delivery is enabled, the publisher sends between those transactions. See the [worker](../src/main/kotlin/com/finops/outbox/internal/OutboxWorker.kt), [V10 migration](../src/main/resources/db/migration/V10__outbox_recovery.sql), and [PostgreSQL worker tests](../src/test/kotlin/com/finops/outbox/OutboxWorkerIntegrationTest.kt).

### Publish and consume

```mermaid
sequenceDiagram
    participant P as Outbox publisher
    participant O as Financial PostgreSQL connection
    participant K as Authenticated Kafka topic
    participant C as Transfer Completion group
    participant D as Transfer Completion PostgreSQL
    participant N as Notifications group
    participant S as Notifications PostgreSQL
    P->>O: Claim one event and commit
    P->>K: Send v1 event keyed by transferId
    par Broker accepts publication
        K-->>P: Confirm broker acceptance
        P->>O: Guarded acknowledgment and commit
    and Transfer Completion group
        K->>C: Deliver in partition log order
        C->>D: Commit projection and receipt or matching quarantine
        C->>K: Commit completion group offset
    and Notifications group
        K->>N: Deliver same record independently
        N->>N: Check quarantine and validate original bytes
        alt Processing succeeds
            N->>S: Commit notification and receipt or verify exact duplicate
            N->>K: Commit Notifications offset
        else Permanent record failure
            N->>S: Commit or verify matching quarantine
            N->>K: Commit Notifications offset
        else Dependency failure, offset gap, or mismatched bytes
            N->>N: Block affected partition
        end
    end
```

A send failure or an uncertain result leaves the event recoverable after lease expiry and its retry deadline. A dependency failure or offset gap preserves the failed offset and holds the affected partition. Kafka authenticates the publisher and both consumers separately and restricts who can write. Each consumer uses only the validated record to derive its effect. The outbox and trusted publisher establish financial commit provenance. See [ADR 0014](adr/0014-kafka-transfer-event-delivery.md).


### Controlled replay and release

```mermaid
sequenceDiagram
    participant O as Authenticated operator CLI
    participant Q as Transfer Completion PostgreSQL recovery
    participant N as Notifications PostgreSQL recovery
    participant P as Outbox PostgreSQL recovery
    alt Transfer Completion replay permission
        O->>Q: Start one attempt with audited reason
        Q-->>O: Original record under session ownership
        O->>Q: Apply the validated effect and resolve in one commit
    else Notifications replay permission
        O->>N: Start one attempt in its own quarantine
        N-->>O: Original record under session ownership
        O->>N: Apply or deduplicate and commit resolution and audit
    else Release permission
        O->>P: Release one parked event with audited reason
    end
```

Replay leaves live offsets unchanged. The per-entry replay guard prevents overlapping processing and allows recovery to detect an interrupted attempt. Release preserves the immutable event and starts a fresh attempt burst. The normal publisher obtains a new token before sending. See [operator grants](../scripts/grant-event-recovery-operators.sql) and [ADR 0015](adr/0015-event-failure-recovery.md).


## Payment intent and provider evidence

```mermaid
sequenceDiagram
    participant C as Internal caller
    participant P as Payment submission
    participant D as PostgreSQL
    participant S as Separate simulator
    C->>P: Submit owned reserved intent
    P->>P: Admit within per-instance limit
    P->>S: Authenticated identity lookup
    S-->>P: Process identity
    P->>D: Lock Account, Ledger balance, and Payment
    P->>D: Commit SUBMISSION_STARTED, pin, attempt one, and recovery window
    D-->>P: Confirm commit and release locks
    P->>S: POST original request and pinned identity
    S-->>P: Snapshot or uncertain response
    P->>D: Record evidence under current Payment lock
    opt Retryable failure within budget
        P->>D: Allocate and commit next attempt
        P->>S: POST same request and pin
        S-->>P: Snapshot or uncertain response
        P->>D: Record evidence in a new transaction
    end
    alt Winning invocation exits normally
        P->>D: Close dispatch window with original fence
        P-->>C: Return observation with hold unchanged
    else Invocation aborts or close is uncertain
        Note over D: Recovery can use database expiry
    end
    opt Trusted explicit apply of confirmed outcome
        C->>P: Apply stored terminal evidence
        P->>D: Lock Account, Ledger balances, and Payment
        D-->>P: Commit exact settlement or hold release
        P-->>C: Return saved application outcome
    end
```

The simulator binds a provider request ID before execution. Timeout before execution and response loss after execution can both be ambiguous to FinOps. Read-only lookup against the pinned simulator distinguishes its provider-side state without advancing it. A replacement process rejects the old pin. Recovery eligibility follows a confirmed window close or database expiry. See [ADR 0018](adr/0018-simulated-provider-integration.md).

## Payment reservation and cancellation

```mermaid
flowchart TD
    Command["Internal reserve or cancel"] -->|Cancel, existing result, or before cutover| Begin["Start Read Committed attempt"]
    Command -->|New post-cutover reserve| Risk["Preflight owner and fetch risk decision outside JDBC"]
    Risk --> Begin
    Begin --> Lock["Verify owner and lock Account, balance, then Payment"]
    Lock --> Decision{"Exact retry or valid state change?"}
    Decision -->|Exact retry| Read["Read original hold result"]
    Decision -->|Rejected| Reject["Return typed rejection"]
    Decision -->|Reserve| Funds["Check active account and available funds"]
    Funds -->|Eligible| Reserve["Create hold and advance payment to RESERVED"]
    Funds -->|Insufficient or inactive| Reject
    Decision -->|Cancel| Cancel["Release hold and advance payment to CANCELLED"]
    Reserve --> Charge["Verify and charge when risk is active"]
    Charge --> Commit["Validate paired state and commit"]
    Cancel --> Commit
    Read --> Commit
    Commit --> Result["Return committed result"]
    Begin -.->|Confirmed retryable abort| Retry["Finish rollback and JDBC cleanup"]
    Retry -->|Attempts remain| Begin
```

A hold changes availability and leaves the booked projection unchanged. Cancelling a reserved intent on a blocked account releases the hold while the Account block stays in force. Submission and cancellation check the same lock order. A committed start ends pre-submission cancellation and retains the hold. Ambiguity and elapsed time preserve the hold. The settlement fixture demonstrates consumption and the matching booked debit in one commit. Phase 5.4 applies settlement directly against existing EUR simulation cash. See [PaymentService](../src/main/kotlin/com/finops/payment/PaymentService.kt), [LedgerReservations](../src/main/kotlin/com/finops/ledger/LedgerReservations.kt), and [V14](../src/main/resources/db/migration/V14__balance_reservations.sql).


## Payment reversal confirmation and application

```mermaid
sequenceDiagram
    participant C as Trusted internal caller
    participant P as Payment
    participant S as Original pinned simulator
    participant D as PostgreSQL
    C->>P: Request reversal lookup for settled payment
    P->>S: Authenticated read-only lookup
    alt Matching confirmation
        S-->>P: Return verified reversal details
        P->>D: Recheck settlement and commit immutable confirmation
        D-->>P: Return recorded evidence
        P-->>C: Return confirmation
    else Missing, invalid, or unavailable response
        S-->>P: Lookup fails or finds no confirmation
        P-->>C: Return lookup outcome without a new confirmation
    end
    opt Trusted explicit apply of previously recorded confirmation
        C->>P: Apply recorded reversal
        P->>D: Lock Account, Ledger balances, and Payment
        D-->>P: Commit exact inverse or return a prior result
        P-->>C: Return apply result
    end
```

A replacement simulator cannot confirm an operation bound to the old process. The verified confirmation and recovery work commit together and remain usable after the simulator becomes unavailable. A failed inverse posting preserves the settled payment, consumed hold, and reversal confirmation. [Reversal lookup](../src/main/kotlin/com/finops/payment/internal/settlement/PaymentReversalLookup.kt) · [V16](../src/main/resources/db/migration/V16__payment_settlement_and_reversals.sql)


## Payment outcome recovery

```mermaid
flowchart TD
    Produced["Start or reversal confirmation commits with work"]
    Produced --> Due{"Window and lease clear, work due, budget and capability available"}
    Due -->|Wait| Queue["Retain work and existing financial state"]
    Due -->|Ready| Claim["Commit claim, attempt, lease and next due time"]
    Claim --> Fact{"Read committed evidence and effects"}
    Fact -->|Effect exists| Complete["Fenced completion using saved result"]
    Fact -->|Stored evidence and apply enabled| Apply["Commit guarded financial apply and work completion"]
    Fact -->|Needs status| Status["Authenticated pinned GET outside JDBC"]
    Status -->|Matching snapshot| Evidence["Record evidence in a separate fenced transaction"]
    Evidence -->|Terminal and apply enabled| Apply
    Evidence -->|Pending, stale or apply disabled| Retry["Record disposition and respect persisted due time"]
    Status -->|Missing or transient| Retry
    Status -->|Pin mismatch or conflict| Handoff["Record durable reconciliation handoff"]
    Evidence -->|Revision conflict| Handoff
    Handoff -->|Authorized audited single-item requeue| Due
    Retry -->|Budget remains| Due
    Retry -->|Exhausted and unresolved| Handoff
    Claim -.->|Crash or unknown claim commit| Queue
    Apply -.->|Expired before commit| Queue
    Apply -.->|Uncertain commit response| Recheck["Recheck durable work and financial result on a later cycle"]
```

A late reply cannot mutate Payment with an expired or replaced claim. Expiry and persisted delay both constrain takeover. Each committed claim counts, even before status starts. After an uncertain apply commit, the next cycle reads the saved effect and work state. Unresolved payments retain their hold. Operators can read the restricted diagnostics view. The reconciliation CLI records dispositions and can requeue eligible parked work. [Worker](../src/main/kotlin/com/finops/payment/internal/recovery/PaymentRecoveryWorker.kt) · [V17](../src/main/resources/db/migration/V17__payment_recovery.sql) · [Runbook](phases/5.5.md#activation-and-rollback)


## Payment reconciliation

```mermaid
flowchart TD
    Start["Operator starts a run for one instance and UTC window"]
    Start --> Manifest["Read export manifest"]
    Manifest --> Page["Validate page and atomically commit checkpoint"]
    Page -->|More pages| Page
    Page -->|End of sequence| Freeze["Freeze FinOps candidate and counterpart facts"]
    Manifest -.->|Unavailable| Gap["Record affected coverage gap"]
    Page -.->|Unverifiable input| Gap
    Gap --> Freeze
    Freeze --> Keys["Persist key lookups against the same snapshot"]
    Keys --> Compare["Compare saved inputs and coverage"]
    Keys -.->|Snapshot lost| KeyGap["Record gaps for unchecked keys"]
    KeyGap --> Compare
    Compare --> Finding["Append finding transitions in evidence order"]
    Replay["Operator replays a saved run"] --> ReplayReport["Compare frozen inputs and return the saved-run result"]
    Finding --> Review["Authorized disposition or guarded requeue"]
    Review -->|Requeue| Worker["Payment recovery uses its existing guards"]
```

A comparator uses exact minor amounts and separates provider evidence from the local application state. An export credential can read manifest and page routes. Export rows remain investigative evidence. The authenticated database login attributes operator commands, and a successful requeue commits with its audit and prior attempt history. [V18](../src/main/resources/db/migration/V18__payment_reconciliation.sql) · [V19](../src/main/resources/db/migration/V19__reconciliation_operator.sql) · [Phase 6.1 runbook](phases/6.1.md#operation-and-cutover)

## Shared risk admission

```mermaid
flowchart TD
    Preflight["Verify authority and check for an exact prior result"] --> HTTP["Fetch signed decision outside JDBC"]
    HTTP --> Begin["Start fresh Read Committed attempt"]
    Begin --> Locks["Take existing financial locks and recheck replay, eligibility, and funds"]
    Locks -->|Replay won| Replay["Return the committed result"]
    Locks --> Stage["Stage sealed transfer or paired reservation"]
    Stage --> Verify["Match actual command and verify HMAC under key and policy locks"]
    Verify --> Budget["Lock customer and currency budget last and sample PostgreSQL UTC time"]
    Budget --> Commit["Commit effect, immutable charge, and daily usage together"]
    Begin -.->|Confirmed abort or expiry| Clean["Complete rollback and JDBC cleanup"]
    Clean --> Attempts{"Attempts remain?"}
    Attempts -->|Yes and approval still valid| Begin
    Attempts -->|Yes and approval expired| HTTP
    Attempts -->|No| Unavailable["Return the final failure"]
    Begin -.->|Unknown commit outcome| Unknown["Surface uncertainty to caller"]
```

Transfer takes Account and Ledger balance locks. Reservation takes Account, Ledger balance, then Payment before staging the hold. PostgreSQL uses the same customer/currency advisory lock across midnight and computes the UTC day only after acquiring it. A committed result retains its sampled date. A valid signed denial or an unusable decision rolls back the staged work. See the [V20 guard](../src/main/resources/db/migration/V20__risk_assessment.sql), [RiskAdmission](../src/main/kotlin/com/finops/risk/RiskAdmission.kt), and [RetryingTransaction](../src/main/kotlin/com/finops/shared/RetryingTransaction.kt).

## Kind deployment

The Makefile builds the executable JAR on the host. A unique migration Job runs Flyway against the release's bundled migrations and applies role grants before Helm updates the app. The infrastructure remains outside the app rollback.

```mermaid
flowchart TD
  Start["Resolve named Kind target and image"] --> Gate{"Existing app and changed schema?"}
  Gate -->|Yes| Record{"Matching compatibility record?"}
  Record -->|No| Stop["Stop before migration"]
  Record -->|Yes| Bootstrap
  Gate -->|No| Bootstrap{"Broker bootstrap and DB capacity checks pass?"}
  Bootstrap -->|No| Stop
  Bootstrap -->|Yes| Migration{"Migration and grants Job completes?"}
  Migration -->|No| Halt["Report failure and preserve the serving revision"]
  Migration -->|Yes| Rollout{"New FinOps revision ready?"}
  Rollout -->|Yes| Success["Report deploy success"]
  Rollout -->|No| Restore{"Compatible preceding revision?"}
  Restore -->|Yes| Rollback["Restore app revision and retain database and broker state"]
  Restore -->|No| Diagnose["Report failed deployment for inspection"]
```

[Kind control script](../scripts/kind-dev.sh) · [Migration Job](../deploy/jobs/migrate.yaml) · [Phase 7.1 operation](phases/7.1.md#operation)
