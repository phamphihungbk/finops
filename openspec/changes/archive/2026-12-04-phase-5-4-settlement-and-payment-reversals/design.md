# Phase 5.4 design — Settlement and Payment Reversals

## Context

[ADR 0002](../../../../docs/adr/0002-money-and-ledger.md) makes sealed double-entry history authoritative. [V14](../../../../src/main/resources/db/migration/V14__balance_reservations.sql) verifies the consumed-hold link using a fixture-only settlement classification. [ADR 0016](../../../../docs/adr/0016-payment-domain-and-state-machine.md) keeps the original provider terminal snapshot immutable, and [ADR 0018](../../../../docs/adr/0018-simulated-provider-integration.md) keeps provider HTTP outside financial transactions. [ADR 0012](../../../../docs/adr/0012-transfer-reversals.md) supplies a verified example of reciprocal journal linkage and a new exact inverse journal.

## Goals / Non-Goals

**Goals**

- Apply confirmed success, rejection, and provider-originated reversal exclusively from durable verified evidence.
- Preserve correct booked and available funds under retries, concurrent debits, and permitted SQL writes.
- Retain the entire original intent, provider evidence, settlement history, and later reversal history.

**Non-Goals**

- Partial capture or reversal, a separate clearing account, new customer or admin routes, provider reversal initiation, polling, and durable recovery.

## Decisions

### Accounting and lifecycle

Use the existing EUR simulation cash asset. Continue exact positive integer minor units with currency equality and obtain amount, currency, and source from immutable PostgreSQL records. Book movement through the existing journal seal and projection writer.

| Committed effect | Payment state | Hold state | Balanced journal |
| --- | --- | --- | --- |
| Apply confirmed success | `SETTLED` | `CONSUMED` with settlement journal link | Debit original customer liability and credit existing EUR simulation cash |
| Apply confirmed rejection | `REJECTED` | `RELEASED` | None |
| Apply confirmed provider reversal after settlement | `REVERSED` terminal | Original `CONSUMED` hold retained | Debit the same EUR simulation cash and credit the same customer liability |

A reservation leaves booked funds intact. Consuming the full reservation reduces booked and active holds by the same amount, so settlement leaves availability unchanged by itself. A rejection releases available funds without a booked effect. Reversal restores booked funds through an exact inverse of the persisted settlement postings, and the original hold remains consumed. Preserve other holds and existing range guards. A blocked source remains blocked after any of these effects. Reapplying current Account eligibility after the provider has completed an operation would leave FinOps' booked position or availability inconsistent with verified evidence.

### Explicit apply and durable identity

Keep evidence recording and financial application separate. A trusted internal outcome command identifies the payment, original provider request, terminal revision, and expected Payment version. Derive the financial effect from the verified stored evidence, with no caller-supplied override for outcome terms. Persist one immutable outcome receipt per payment with its evidence identity and application result. The success receipt identifies the settlement journal. The rejection receipt identifies the released hold. This preserves the original response even after a later reversal.

Verify authority before examining saved results for the caller. An authorized exact repeat returns its stored receipt before comparing versions. A new effect requires the current version under lock and increments it once. Wrong provider identity, revision, or terms fail without mutating state. Provide a saved reversal application receipt with one unique reversal per payment and one reversal UUID. Exact repeats use its saved result, including after `REVERSED`. The unique provider reversal confirmation and the unique local reversal effect are separate durable facts. An accepted reversal can await application while the payment stays `SETTLED`.

### Reversal evidence and trust

Expose a single authenticated read-only v1 reversal lookup against the original pinned simulator. The proposed wire route is `GET /v1/operations/{providerRequestId}/reversal` using the existing authorization and instance headers. Check the original instance pin before reading state. The proposed strict success envelope carries reversal UUID, original provider request UUID, exact minor units, and currency. Verify the response against the original stored settlement, original pin, and supported currency. Keep the existing identity, submit, and status routes. The normal simulator exposes no reversal initiation, advancement, or evidence-generation control.

The invocation first verifies trusted authority and that the payment has settled, then performs HTTP outside JDBC transactions. Use the existing bounded provider adapter settings for a read-only call. On success, use a short guarded transaction to recheck the settlement and store the verified confirmation. Store the original pin and unique reversal UUID, with one immutable confirmation per payment. Exact logical duplicates return the stored confirmation. Changed terms, a second ID for the payment, or reuse of the ID for another payment conflict. Missing or invalid responses and unavailable or replaced simulators leave durable evidence unchanged. Existing committed confirmation remains usable for local apply even when the simulator is offline. The test harness produces confirmed success and later reversal evidence. A wire response's authenticity comes from authenticated transport and instance pinning, while PostgreSQL independently enforces identity and linkage against the stored financial record.

### Ordered transactions and retry boundary

Both apply commands own short Read Committed transaction attempts and reject ambient transactions. Acquire the original Account lock, then every affected Ledger balance lock in PostgreSQL UUID order, including simulation cash for posted effects, then the Payment row. Perform hold and journal mutations within that transaction only. Re-evaluate the evidence, saved result, account lock, version, hold, and range after each lock wait or retry. A release-only path locks the relevant liability and Payment while preserving the common ordering. Evidence recording can use the Payment row lock alone when it never acquires an earlier financial lock afterward.

In settlement, stage consumption of the matching hold and seal the exact journal in the same transaction. The seal must still enforce the floor for remaining active holds. Keep the deferred check requiring a consumed hold to have the matching sealed debit. No other session can use the released availability before the booked change. Reversal checks both projected results within their supported ranges under lock and rolls back all local effects on failure. The separate confirmation remains recorded, and a later apply can recheck current balances.

Reuse the three-attempt policy in [ADR 0010](../../../../docs/adr/0010-postgresql-transfer-concurrency.md). Require SQLSTATE `40P01` or `40001`, confirmed rollback, and transaction-template exit with JDBC cleanup before a retry. Preserve the command identity and preconditions across attempts. Perform bounded backoff outside the transaction. An unknown commit outcome is surfaced and cannot start another automatic attempt. A later exact authorized invocation can discover the saved result if the earlier transaction committed.

### Reciprocal database enforcement and grants

Use a forward Flyway migration and explicit execute grants for trusted internal operations. Payment orchestrates through Ledger's public financial boundary. Ledger retains ownership of holds, exact postings, and the seal. Preserve historical journal types, customer and transfer operations, and payment evidence. Keep direct runtime mutation of Payment, hold, receipt, confirmation, and reversal records denied. Authority to execute the guarded recording operation belongs to the trusted integration boundary.

Enforce exact journal source, payment identity, amount, currency, and both posting accounts. Use commit-time checks for coordinated writes that may be temporarily incomplete in a transaction. Validate from both directions. Each settled or reversed payment must retain the success receipt, the consumed hold, and its original settlement journal. Rejected payments require committed rejection, the matching released hold, and no settlement journal. Each reversed payment requires one confirmation, one applied reversal, and a sealed exact inverse journal. A permitted journal caller cannot commit a settlement or reversal without its matching Payment effect. Keep uniqueness and immutability protections throughout. Neither the old seal's generic balancing check nor Kotlin-only validation provides reciprocal linkage.

### Verification and decision record

Use PostgreSQL Testcontainers for migrations, roles, commit-time invalid and partial SQL, two-session races, and rollback evidence. Reconstruct booked balances from sealed postings and availability from persisted active holds independently. Use a separate authenticated simulator process over HTTP to prove positive and negative confirmation lookup, preserving its original pin across calls. Capture the gap between evidence commit and apply, confirm unknown commit outcomes and fresh retry boundaries, and verify historic records remain immutable. Verify Spring Modulith and related payment, transfer, holds, and provider regressions.

Record the accepted decisions in a new Phase 5.4 ADR and link it from ADRs 0003, 0016, 0017, and 0018. Update the architecture sections and diagrams identified in the proposal. Cover accounting direction, deferred constraints, duplicate-first replay, and evidence boundaries in phase learning material. Keep learner evidence pending.

## Risks / Trade-offs

- Direct simulation cash posting models provider confirmation as the cash movement. The phase does not represent a separate clearing interval.
- A verified reversal can remain unapplied during projection-range or storage failures. Its confirmation remains durable for authorized retry.
- A replacement simulator cannot recover confirmations held only by its predecessor. Existing recorded confirmations remain usable, and Phase 5.5 owns durable recovery.
- New journal types can break older readers even if their own write paths are inactive. Coordinate rollout before the first posting.

## Migration Plan

1. Apply the forward migration while new apply operations are disabled. Keep existing terminal evidence, active holds, lifecycle, journal history, and projections intact. No migration runs a financial apply.
2. Roll out readers that support both new classifications. Keep apply execution unavailable to serving runtimes until all instances are compatible. Verify compatible reads, database grants, and activation controls before enabling guarded apply.
3. For operational rollback, disable new apply and retain committed history, confirmation, and guards. Keep compatible readers after any new journal has committed. An authorized caller can explicitly apply remaining evidence after service is restored.
