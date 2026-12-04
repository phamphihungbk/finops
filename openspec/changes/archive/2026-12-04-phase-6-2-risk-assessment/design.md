# Phase 6.2 design — Risk Assessment

## Context

Transfer checks ownership, replay and reference collisions, and current Account eligibility under ordered locks. New transfer posting and outbox work share its Read Committed transaction. Payment reserve delegates to a guarded Ledger operation that locks Account, balance, and Payment before changing the hold. Duplicate reservation commands and confirmed rolled-back attempts already have defined behavior. The risk admission gate extends those initiation boundaries. [Transfer service](../../../../src/main/kotlin/com/finops/transfer/TransferService.kt) · [Payment service](../../../../src/main/kotlin/com/finops/payment/PaymentService.kt) · [V14 reservation guard](../../../../src/main/resources/db/migration/V14__balance_reservations.sql)

## Goals / Non-Goals

**Goals**

- Enforce one shared customer-and-currency budget across new transfers and reservations, including permitted SQL writes after activation.
- Preserve exact replay, atomic posting, hold authority, and the confirmed-rollback retry boundary.
- Keep simulator approvals narrowly scoped, verifiable in PostgreSQL, and auditable without exposing credentials.

**Non-goals**

- Customer-specific policy overrides, live providers, scoring models, automatic refunds of usage, historical backfill, and new customer or payment HTTP routes.

## Decisions

### Shared policy and immutable charges

Risk owns immutable policy versions, the effective per-currency settings, daily counters, and the charge journal for risk usage. Transfer and Payment own their initiating commands. Ledger owns exact money, holds, balanced immutable postings, and booked projections. Risk usage is gross authorized activity and represents a separate policy measure from booked and available funds.

Store positive exact minor-unit amounts and enforce inclusive caps. Compare the proposed charge with remaining capacity using overflow-safe arithmetic. Use one effective policy for the currency and keep a unique usage aggregate by initiating customer, currency, and UTC date. The immutable charge records operation kind and ID, customer, exact amount and currency, UTC day, admission timestamp, policy version, risk decision ID, and key ID. Enforce unique operation and decision identities. A transfer charges on its first commit and a payment on the reservation commit. Cancellation, confirmed provider rejection, and reversals leave the original charge on its original day. Payment submission, settlement, and recovery use the already authorized hold and create no additional charge. A rolled-back attempt consumes neither capacity nor its decision ID. [Financial invariants](../../../../docs/financial-invariants.md) · [Settlement and reversals ADR](../../../../docs/adr/0019-payment-settlement-and-reversals.md)

Use an independently granted policy-admin operation for live updates. Record the authenticated database login, effective change and version with the operation. Read the effective policy inside admission and serialize policy updates against it. Earlier charges retain their version and amount. A lower cap can leave usage above the new policy and block further charges. A missing policy fails closed for a new authorization.

### Simulator and database verification

Run a separate authenticated HTTP risk simulator with a versioned request and decision format and deterministic synthetic rules. Bound request time and response size. Keep failure modes in integration fixtures. Send operation kind, amount, currency, and a versioned fingerprint, with no raw beneficiary detail. Return a decision ID, outcome, issue time, exclusive expiry, key ID, contract version, and a HMAC-SHA-256 authenticator. Authenticate every decision field, including the operation and any amount or currency attributes the simulator uses to decide. PostgreSQL verifies those attributes against the source operation. This binding keeps the simulator's assessed amount consistent with the admitted amount.

Use a documented deterministic, unambiguous canonical encoding, with domain and fingerprint version tags. Bind transfer actor, operation kind, source, destination, amount in minor units, currency, business reference, and idempotency key. Bind reservation actor, operation kind, payment ID, source, exact beneficiary reference, amount in minor units, and currency. Preserve the existing Payment version check separately. SQL reconstructs the fingerprint from authoritative immutable command inputs under the financial guards. A supplied hash alone cannot authorize an insert or reservation. Test JVM and PostgreSQL against shared vectors, including exact Unicode and maximum minor units.

Use PostgreSQL 17 `pgcrypto` for HMAC verification. Share the secret only with the simulator and a restricted PostgreSQL verifier. Place key provisioning and revocation behind a separate permission. Keep the runtime and policy administration outside the key-access boundary. Use scoped functions, a fixed search path, protected key storage, and a fixed-length authenticator check. Never expose signing material or raw envelopes in ordinary diagnostics or provisioning output. Verify the approved time bounds against PostgreSQL admission time, including an exclusive expiry and a configurable maximum approval lifetime. A proposed implementation uses separately configurable timeout and clock-skew bounds, exercised with deterministic tests. [PostgreSQL 17 HMAC support](https://www.postgresql.org/docs/17/pgcrypto.html#PGCRYPTO-HMAC)

Allow overlapping verification keys. Provision a replacement before the simulator issues approvals with it. Retain the prior key during planned rotation while its outstanding approvals age out. A revocation racing an admission must have a clear database order. Hold the applicable key and effective policy read locks through the admission attempt and use conflicting update locks for revocation and policy changes. Configuration writers touch their own metadata and acquire no financial locks. Subsequent admissions reject revoked keys. Historical charge and replay results rely on their committed identity and remain independent of current key validity.

### Admission, transaction ownership, and retries

Preserve the existing financial lock order. Transfers acquire both Account rows in their existing order, then the sorted Ledger balance rows. Reservations acquire Account, balance, then Payment and its guarded hold state. Resolve eligible saved results and recheck current ownership and financial eligibility through the existing guarded paths. All new Account, balance, and Payment locks are acquired before the shared budget lock. Read and protect applicable gate, policy, and key metadata within the transaction. Acquire the customer-and-currency budget lock last among the financial locks. It spans UTC dates. Sample PostgreSQL wall time once after acquiring the necessary locks. Use that time for approval validity, UTC date attribution, and the immutable charge. A wait across midnight uses the new day. A later commit keeps the sampled day.

Use the existing Read Committed work for the transfer or reservation. Invoke guarded charge and conditional counter updates in the same attempt as the existing financial writes. If the risk gate rejects an attempt after provisional writes, abort the attempt so the posting, replay record, outbox event, hold, and usage remain atomic. Use a forward migration to enforce reciprocal correspondence between activated first authorizations and their immutable charges. Deferred validation can check evidence at commit, and those checks must avoid acquiring additional Account, balance, or Payment locks. Guard a reservation's initial authorization even when its lifecycle changes again in the same transaction. Use database activation state at the write boundary, with no caller-supplied timestamp controlling exemptions. Keep direct runtime mutation of charge and counter tables unavailable. Test the actual grants, the legacy entry points, and the commit guard with permitted SQL. [Transaction ADR](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md) · [Concurrency ADR](../../../../docs/adr/0010-postgresql-transfer-concurrency.md)

Before risk HTTP, use an authorized read to return an already committed exact replay where possible. Retain the authoritative collision and duplicate-first checks in the transaction, including when the risk result is denial or unavailability. This covers a concurrent exact commit while HTTP is in flight. Preserve existing reference and fingerprint conflicts and ownership checks. A valid matching denial returns a policy rejection. Timeout, invalid envelope, unavailable simulator, and failed verification return distinct retryable risk unavailability for new activity. Transport and malformed results never authorize operation writes. Eligibility, funds, policy, and key status are revalidated under the governing transaction. [Transfer replay ADR](../../../../docs/adr/0011-transfer-idempotent-replay.md)

Keep the retry loop outside the transaction template. The same three total database attempts cover recognized deadlock or serialization aborts and expiry discovered during admission. An eligible retry starts only after confirmed rollback and JDBC cleanup. Reuse approval for the same command while valid. If expired before another attempt or detected under lock, refresh outside the transaction when budget remains. An expiry detected by an attempt consumes that attempt. On the third expiry, return risk unavailability without another refresh. A denied or unavailable refresh ends the invocation with its classified outcome after replay resolution where applicable. Unknown commit outcomes are surfaced for exact replay. Every actual fresh attempt samples PostgreSQL time again.

### Verification and decision record

Use PostgreSQL Testcontainers and a separate simulator JVM over HTTP. Exercise the real roles and legacy SQL entry points. Observe lock ordering, midnight contention, and rollback from independent PostgreSQL sessions. Use controlled clock fixtures and barriers for exact expiry, revocation, cap updates, and overlapping use from different accounts. Independently reconstruct daily usage from immutable charges and compare financial snapshots and booked and available funds. Record outcomes by acceptance scenario and retain the current replay, outbox, balance, settlement, and recovery checks.

Propose a new ADR linked from the transaction, concurrency, replay, reservations, and settlement ADRs. Update affected architecture diagrams, the financial invariants, the activation runbook, and learning record during implementation. Review all affected documentation against verified final code before archive.

## Risks / Trade-offs

- The customer-and-currency lock serializes authorizations across that customer's accounts. Keep network waits outside JDBC and hold budget locks only during the guarded admission attempt.
- The verifier uses a shared secret. Privileged simulator and database key holders are inside the trust boundary. Rotate keys through the restricted path and keep policy management separate.
- A simulator outage pauses new authorizations. Existing effects and authorized exact replays use their committed state.
- Historical charges are absent by design. A coordinated clean-day cutover gives the first enforced day a clear starting point.

## Migration Plan

1. Apply forward migrations in a compatible pre-activation state. Provision policy and verification keys and test the simulator and restricted grants. Existing records keep their prior authorization and timing.
2. Pause and drain new transfers and reservations before the coordinated UTC day boundary. Verify every serving writer is compatible, the simulator and policies are ready, and the database gate is scheduled or enabled under the approved cutover procedure. Resume only once the UTC boundary and database enforcement are confirmed. Historical activity has no backfill.
3. If operational rollback is necessary after activation, pause new authorizations and keep the database enforcement gate active. Preserve usage, charges, authorized exact replay, and existing Payment settlement, release, reversal, and recovery. Resume new authorizations through compatible writers when the dependency is restored.
