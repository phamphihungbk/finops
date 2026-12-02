# Phase 3.6 — Transfer idempotency

Engineering verification and learner evidence are independent. See [implementation progress](../implementation-progress.md#phase-36-verification).

## Objectives

- Explain the different jobs of a business reference and a request key.
- Trace a duplicate from Spring MVC through PostgreSQL uniqueness and the transfer transaction.
- Preserve exact money and financial effects when the original HTTP response is lost.
- Explain how canonical request versions and stored response values survive later API changes.

## Guided walkthrough

1. [TransferController](../../src/main/kotlin/com/finops/transfer/internal/TransferController.kt) validates exactly one UUID header before calling the Spring service. The JWT provides customer identity. The key alone grants no access. The controller returns the committed snapshot and adds the replay header only for replays.
2. [TransferReplay](../../src/main/kotlin/com/finops/transfer/internal/TransferReplay.kt) serializes the success DTO and fingerprints the typed command. Money's exact minor units make equivalent decimal spellings canonical. A fixed byte order and explicit currency code avoid dependence on JVM object hashes, locale, or JSON serialization.
3. [TransferService](../../src/main/kotlin/com/finops/transfer/TransferService.kt) locks the Account pair and checks ownership. It resolves a replay before debit eligibility or balance checks and rechecks authorization to the original source. On a new request, the transaction builds and inserts the provisional record, then Ledger posts and seals.
4. [PostgresTransferRepository](../../src/main/kotlin/com/finops/transfer/internal/PostgresTransferRepository.kt) uses both unique constraints and a single scoped query with key precedence. Under Read Committed, the fresh query after an insert conflict sees a competing committed row. An insufficient-funds exception rolls back the insert and the tentative key. The winner's journal and balance updates commit together.
5. [V6](../../src/main/resources/db/migration/V6__transfer_idempotency.sql) keeps replay data on the immutable transfer row. The schema accepts grandfathered V5 rows with no replay record. [ADR 0011](../adr/0011-transfer-idempotent-replay.md) records the current contract and the rollout gate.

## Exercises

1. **Lose a response.** Use disposable accounts and submit a keyed transfer. Discard the first response, then send the same request. Compare `Location`, JSON values, replay header, and the journal and projections from a fresh transaction. Which values identify the original result?
2. **Reject then retry.** Attempt a transfer against insufficient funds. Inspect the transfer row lookup. Add funds and retry with the same key and payload. Where did the first binding go, and which eligibility checks rerun?
3. **Force conflicts.** Run `./gradlew test --tests '*TransferIntegrationTest'`. Compare the observed outcomes for same-key contenders, fresh-key reuse of the business reference, and identical keys scoped to different customers. Which unique constraint decides each case?
4. **Inspect an old fingerprint.** Run `./gradlew test --tests '*TransferFingerprintTest'`. Sketch a version 2 plan and explain how a version 1 request and response will remain replayable without rewriting the transfer.
5. **Observe authorization on replay.** Use the HTTP suite or an opted-in local environment to replay after blocking the source. Then retry with a different customer's token. Explain how account lifecycle and current access play different roles.

## Knowledge check

1. When does an idempotency key become durably bound, and why is an insufficient-funds result absent?
2. Which fields are part of the fingerprint, and why use exact minor units and a version?
3. What can a losing `INSERT … ON CONFLICT DO NOTHING` see in its statement snapshot?
4. Why does the repository resolve both references in one query after a conflict?
5. What can change after the first commit while an authorized replay still succeeds?
6. Why does a new key with an existing business reference return a conflict?
7. How do you verify that one transfer, one balanced journal, and both projections reflect one financial effect?
