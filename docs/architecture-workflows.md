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

Transfer locks Accounts in PostgreSQL UUID order and checks source ownership. It stores the expected event ID with the replay binding. A matching replay returns the stored receipt. It skips posting and event recording. A new success commits the replay binding, transfer, sealed journal, updated balances, and one completion event together.

```mermaid
flowchart TD
    Start["Validate request"] --> Begin["Start Read Committed attempt"]
    Begin --> Account["Lock Accounts and check owner"]
    Account --> Decision{"Replay, conflict, or eligible?"}
    Decision -->|Authorized match| Replay["Return stored receipt"]
    Decision -->|Conflict or rejection| Reject["Reject without a new effect"]
    Decision -->|New transfer| Claim["Insert transfer and replay binding"]
    Claim -->|Insert won| Ledger["Check locked available funds and seal journal"]
    Claim -->|Insert collision| Collision["Resolve winning row"]
    Ledger --> Outbox["Append TransferCompleted v1"]
    Outbox --> Commit["Commit financial effect and event"]
    Commit --> Success["Return new receipt"]
    Ledger -->|Business rejection| Rollback["Roll back attempt"]
    Rollback --> Reject
    Begin -.->|Database abort during attempt or commit| Abort["Exit template and clean up JDBC"]
    Abort --> Retry{"Retry allowed after rollback?"}
    Retry -->|Yes| Begin
    Retry -->|No| Failure["Report storage failure"]
```

The collision path resolves to a replay or conflict. The retry loop sits outside `TransactionTemplate.execute()`. It requires confirmed rollback and a recognized PostgreSQL deadlock or serialization abort, with at most three total attempts. See [TransferService](../src/main/kotlin/com/finops/transfer/TransferService.kt), [RetryingTransaction](../src/main/kotlin/com/finops/shared/RetryingTransaction.kt), [idempotency ADR](adr/0011-transfer-idempotent-replay.md), and [confirmed-abort regression](../src/test/kotlin/com/finops/transfer/invariants/FinancialInvariantSchedulesTest.kt).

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
    participant C as Completion consumer
    participant D as Restricted PostgreSQL connection
    P->>O: Claim one event and commit
    P->>K: Send v1 event keyed by transferId
    par Publisher observes broker acceptance
        K-->>P: Confirm broker acceptance
        P->>O: Guarded acknowledgment and commit
    and Consumer processes the appended record
        K->>C: Deliver in partition log order
        C->>C: Check quarantine and validate original bytes
        alt Processing succeeds
            C->>D: Commit receipt and projection or confirm duplicate
            C->>K: Commit record offset
        else Permanent record failure
            C->>D: Commit quarantine or verify existing matching entry
            C->>K: Commit record offset
        else Dependency failure or evidence mismatch
            C->>C: Hold affected partition and continue polling healthy partitions
        end
    end
```

A send failure or an uncertain result leaves the event recoverable after lease expiry and its retry deadline. A dependency failure or offset gap preserves the failed offset and holds the affected partition. Kafka authenticates the publisher and consumer separately and restricts who can write. The consumer uses only the validated record to derive its effect. The outbox and trusted publisher establish financial commit provenance. See [ADR 0014](adr/0014-kafka-transfer-event-delivery.md).


### Controlled replay and release

```mermaid
sequenceDiagram
    participant O as Authenticated operator CLI
    participant Q as Consumer PostgreSQL recovery operations
    participant P as Outbox PostgreSQL recovery operations
    alt Replay permission
        O->>Q: Start one attempt with audited reason
        Q-->>O: Original record under session ownership
        O->>Q: Apply the validated effect and resolve in one commit
    else Release permission
        O->>P: Release one parked event with audited reason
        P-->>O: Event eligible under existing deadlines
    end
```

Replay leaves live offsets unchanged. The per-entry replay guard prevents overlapping processing and allows recovery to detect an interrupted attempt. Release preserves the immutable event and starts a fresh attempt burst. The normal publisher obtains a new token before sending. See [operator grants](../scripts/grant-event-recovery-operators.sql) and [ADR 0015](adr/0015-event-failure-recovery.md).


## Payment intent and provider evidence

```mermaid
sequenceDiagram
    participant C as Internal caller
    participant P as Payment module
    participant A as Account ownership
    participant D as Guarded PostgreSQL operation
    participant T as Integration fixture
    participant S as In-memory simulator
    C->>P: Create intent with source and exact Money
    P->>A: Verify owner and currency
    P->>D: Commit CREATED intent and both IDs
    D-->>P: Return committed version-zero intent
    P-->>C: Return created intent
    opt Evidence path exercised by tests
        T->>D: Seed SUBMISSION_STARTED and active hold as migration owner
        T->>S: Submit with persisted provider request ID
        S-->>T: Matched snapshot or ambiguous observation
        T->>P: Record observation and expected payment version
        P->>D: Match intent and guard the transition
        D-->>P: Commit new evidence or return a no-op or conflict
        P-->>T: Return transition result
    end
```

The simulator is process-local. A timeout before execution and a response lost after execution produce the same ambiguous observation. A matching status lookup in the simulator can distinguish the two provider-side states. Phase 5.3 adds the production provider call. An active hold protects funds while the outcome is unresolved. A confirmed provider result leaves the local lifecycle at `SUBMISSION_STARTED` until the later financial effect commits. See [ADR 0016](adr/0016-payment-domain-and-state-machine.md).

## Payment reservation and cancellation

```mermaid
flowchart TD
    Command["Internal reserve or cancel"] --> Begin["Start Read Committed attempt"]
    Begin --> Lock["Verify owner and lock Account, balance, then Payment"]
    Lock --> Decision{"Exact retry or valid state change?"}
    Decision -->|Exact retry| Read["Read original hold result"]
    Decision -->|Rejected| Reject["Return typed rejection"]
    Decision -->|Reserve| Funds["Check active account and available funds"]
    Funds -->|Eligible| Reserve["Create hold and advance payment to RESERVED"]
    Funds -->|Insufficient or inactive| Reject
    Decision -->|Cancel| Cancel["Release hold and advance payment to CANCELLED"]
    Reserve --> Commit["Validate paired state and commit"]
    Cancel --> Commit
    Read --> Commit
    Commit --> Result["Return committed result"]
    Begin -.->|Confirmed retryable abort| Retry["Finish rollback and JDBC cleanup"]
    Retry -->|Attempts remain| Begin
```

A hold changes availability and leaves the booked projection unchanged. Cancelling a reserved intent on a blocked account releases the hold while the Account block stays in force. Ambiguity and elapsed time preserve the hold. The settlement fixture demonstrates consumption and the matching booked debit in one commit. A production settlement operation and clearing entries belong to Phase 5.4. See [PaymentService](../src/main/kotlin/com/finops/payment/PaymentService.kt), [LedgerReservations](../src/main/kotlin/com/finops/ledger/LedgerReservations.kt), and [V14](../src/main/resources/db/migration/V14__balance_reservations.sql).
