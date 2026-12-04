# Financial invariants

Phase 0 establishes design constraints. Phase 3 validates enforcement against PostgreSQL.

## Initial working assumptions

- Customer accounts are EUR-only and financial arithmetic is same-currency. No overdraft is allowed on customer accounts.
- Money supports EUR (2 decimal places), JPY (0), and KWD (3), with signed minor units from `-Long.MAX_VALUE` to `Long.MAX_VALUE`. Parse decimal strings exactly, reject fractional minor units and overflow, and serialize fixed-scale decimal strings. Positive transfer and posting magnitudes are separate business rules. Ledger postings store `BIGINT` plus a currency code. See [ADR 0006](adr/0006-money-representation.md).
- Treat customer deposits as credit-normal liabilities on FinOps' books. The ledger owns journal accounts. Customer liability accounts reference customer accounts. System accounts belong to the simulation. Debit-normal assets increase on debit. Credit-normal liabilities and equity increase on credit.
- Fund accounts with authorized synthetic entries that debit a simulation cash asset and credit a customer liability. Internal transfer debits the sender liability and credits the recipient liability. An outbound payment settlement debits the customer liability and credits the existing EUR simulation cash asset.
- Posted journal entries are authoritative for booked balance. Store a transactionally updated projection for reads and authorization. Active reservation records are authoritative for holds. Available balance equals booked balance less active holds.
- Reservations reduce available balance and leave booked balance unchanged. Settlement consumes a hold as it posts the agreed amount. Failed or cancelled operations may release a hold only once the provider outcome authorizes release. Ambiguous payment outcomes retain the hold until resolved.
- Use one full reversing journal for an eligible original. The reversal swaps debit and credit postings and records actor, reason, and original reference. An internal reversal that would overdraw the recipient is rejected under the initial policy. A completed external payment reversal requires a confirmed provider reversal.

## Enforcement

| Invariant | Planned enforcement |
| --- | --- |
| Debit equals credit for each currency in each posted entry | Implemented in Phase 3.2. Check sides, positive amounts, and composite currency keys. Seal validates both totals. An unsealed journal cannot commit. |
| Posted entries and postings remain immutable | Implemented in Phase 3.2 by SQL mutation guards and documented restricted grants. Future corrections append compensating entries. Privileged owners can change guard definitions. |
| One posting effect per operation | Phase 3.4 uniquely binds an actor and business reference to a completed transfer and binds the transfer to one balanced journal. Future reversals will require a unique original-entry reference. |
| Available funds never become negative | Serialize all balance-changing operations with a shared per-account locking protocol. Lock multiple rows in a stable order and validate availability using current locked values. Add row-local balance checks where applicable. |
| Projection agrees with authoritative records | Phase 3.3 updates booked balances in the seal transaction. A read-only independent aggregate reports differences. Future holds contribute to available balance. |
| Financial effects are atomic | Use one DB transaction for transfer state, postings, balances, idempotency, and outbox when present. Inject failures between writes and verify whole-operation rollback. |
| Replay preserves financial effects | Uniqueness by authenticated caller, operation, and key. Atomically claim and persist a canonical fingerprint and result. Replay matching requests and reject conflicting ones. Recheck access to returned resources. |
| Delivery and provider retries are safe | Deduplicate consumer effects by consumer and event ID in the effect transaction. Use one stable provider key and conditional payment transitions. Use status evidence before retrying uncertain actions. |

## Open decisions and deadlines

| Decision | Resolve in |
| --- | --- |
| Operation-specific limits and multi-account financial lock order | 3.4 and 3.5 |
| Operational funding actor, durable audit policy, and any additional chart accounts | Before granting operational funding or adding new sources |
| Projection rebuild procedure and exact account lifecycle locking protocol | 3.3–3.5 |
| Reservation expiry, delayed settlement, partial capture, and clearing-account model | 5.2–5.4 |
| Provider status authority, reconciliation resolution process, and daily limit window and reversal treatment | 5.5 and 6.1–6.2 |

The project uses these defaults to plan tests and interfaces. Resolve open items before implementing the behavior they govern.

## Account closure prerequisite

Phase 2 exposes only activation, blocking, and unblocking. The account table rejects `CLOSED` until the closing operation can verify zero booked balance, zero reserved funds, no unresolved payments, and no outstanding financial obligations against authoritative records. The future closing transaction must coordinate those checks with new financial operations. The account module's point-in-time eligibility query is a snapshot. Financial writers use its transaction-required locked eligibility check. See [ADR 0005](adr/0005-account-lifecycle-and-access.md).

## Phase 3.2 posting guarantees

Ledger is the authoritative source of financial postings. Each persisted posting is positive, currency-aligned, and belongs to a complete sealed journal. Domain and database balance checks use wide sums. Funding claims a unique business reference before provisioning and holds Account's lifecycle lock through commit. Phase 3.3 derives booked and available customer balances from sealed postings. See [ADR 0007](adr/0007-ledger-accounting-and-posting.md).

## Phase 3.3 balance guarantees

Sealing applies per-account normal-side deltas in the same PostgreSQL transaction. Wide arithmetic validates the final signed Money range and customer nonnegativity before narrowing. Holds are absent, so available equals booked. A verified owner with no ledger liability receives zero, while a missing projection for a known liability is an integrity failure. Projection drift repair reads sealed history under writer exclusion and never edits the history. See [ADR 0008](adr/0008-ledger-balance-projection.md).


## Phase 3.4 transfer guarantees

Transfer and Ledger commit together. The sender's liability debit and recipient's liability credit match the exact transfer magnitude, so customer booked value is conserved within that currency. PostgreSQL validates both directions of the transfer-to-journal link at commit. A failed operation rolls back the transfer, posting effects, and any newly provisioned recipient liability. Transfer holds customer Account row locks through commit, in UUID order, and Ledger checks funds on locked projection rows. These checks complement the nonnegative and numeric-range checks in the seal trigger. A duplicate reference can cause at most one financial effect. See [ADR 0009](adr/0009-internal-transfer-transaction.md).

## Phase 3.6 transfer replay

A transfer success binds the request key for the life of the immutable transfer. The fingerprint and original result commit atomically with the journal and projections. A rolled-back attempt releases the key. Replay requires current access and leaves financial history unchanged. The separate business reference still prevents a second posting under another key. See [ADR 0011](adr/0011-transfer-idempotent-replay.md).

## Phase 3.7 transfer reversal guarantees

An authorized admin can append one exact inverse journal within seven elapsed days while both accounts are active. An insufficient-funds rejection leaves the original transfer available for retry until its original deadline. A unique reversal link and reciprocal journal checks protect the effect in PostgreSQL. The admin identity, reason, replay binding, inverse journal, and both projections share the commit. The participant views expose the reversal timestamp. See [ADR 0012](adr/0012-transfer-reversals.md).

## Phase 3.8 verification

Seeded mixed histories and controlled PostgreSQL schedules verify existing funding, transfer, and reversal guarantees together. The test suite compares a command model with committed effects and independently reconstructs projected balances from sealed postings. It also checks failed attempts through a separate JDBC session and verifies that a competing duplicate and retry commit one effect. See the [acceptance evidence](phases/3.8.md#acceptance-evidence), [ADR 0010](adr/0010-postgresql-transfer-concurrency.md), [ADR 0011](adr/0011-transfer-idempotent-replay.md), and [ADR 0012](adr/0012-transfer-reversals.md).

## Phase 4.1 outbox guarantee

Each new internal transfer must commit one `TransferCompleted` v1 event with the matching expected event ID and completion instant. PostgreSQL rejects missing, orphaned, duplicate, or mismatched events even for permitted SQL writers. Transfer replays, rejections, funding, and reversals produce no completion event. Publication claims and acknowledgments operate on committed outbox rows in separate short transactions. See [ADR 0013](adr/0013-transactional-outbox.md).


## Phase 5.2 hold guarantees

An active hold binds the full immutable amount of one payment to its source liability. Payment lifecycle and hold state commit together. Ledger derives availability from booked funds less the exact active sum, and rejects a journal debit that would leave booked funds below that sum. The guard applies to SQL sealing under the runtime role. Pre-submission cancellation releases the hold and terminates the intent atomically. Pending and ambiguous outcomes keep the hold in place. Settlement and its matching booked debit share a commit in the PostgreSQL fixture. See [ADR 0017](adr/0017-balance-reservations.md).


## Phase 5.4 settlement and reversal guarantees

Confirmed success consumes the full hold and records the exact sealed debit and simulation cash credit with the settled payment. Confirmed rejection releases the hold and records no journal. An authenticated pinned reversal confirmation is recorded separately before the inverse journal. The inverse restores the customer liability and debits simulation cash. Database commit checks protect reciprocal links, original history, and the complete effect for each authorized operation. See [ADR 0019](adr/0019-payment-settlement-and-reversals.md).


## Phase 5.5 payment recovery guarantees

Dispatch-window expiry, `NOT_EXECUTED`, provider timeout, and reconciliation handoff leave unresolved holds active. Only matching confirmed terminal evidence can settle or release through the existing guarded operations. A valid live recovery claim is required for evidence writes, and financial apply and work completion commit atomically under the same current claim. The worker never resubmits or repins a provider operation. See [ADR 0020](adr/0020-payment-outcome-recovery.md).


## Phase 6.1 reconciliation guarantees

A reconciliation capture can explain discrepancies and coverage gaps. Only the existing verified Payment evidence paths can authorize settlement, release, or reversal. Requeue changes recovery scheduling and records its audit without changing Payment evidence, active holds, or sealed journals. See [ADR 0021](adr/0021-payment-reconciliation.md).

## Phase 6.2 risk admission guarantees

After coordinated cutover, a new internal transfer or outbound payment reservation commits only with its matching verified immutable charge. Both paths use one gross customer/currency budget per UTC day. PostgreSQL determines the day after acquiring the final shared budget lock. Charges preserve exact minor units, the day and admission time, policy version, and decision and key references. An operation ID and a decision ID can each spend at most once in their defined scope. Rejection, rollback, and authorized exact replay spend zero. Cancellation, provider rejection, and reversals preserve the original charge. Existing Payment submission, settlement, and recovery produce no additional risk charge. See [ADR 0022](adr/0022-risk-assessment.md).
