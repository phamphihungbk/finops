# Phase 3.6 design

**Status** — Approved for implementation. Archived after separate human approval.

## Context

[TransferService](../../../../src/main/kotlin/com/finops/transfer/TransferService.kt) owns the transaction. It locks the Account pair, checks ownership and those accounts' eligibility, claims the business reference, and calls Ledger. The [repository](../../../../src/main/kotlin/com/finops/transfer/internal/PostgresTransferRepository.kt) uses the V5 uniqueness constraint to prevent duplicate business effects. The [controller](../../../../src/main/kotlin/com/finops/transfer/internal/TransferController.kt) currently creates the response after the service returns. [ADR 0010](../../../../docs/adr/0010-postgresql-transfer-concurrency.md) records rollback and retry. The [financial invariants](../../../../docs/financial-invariants.md) require atomic effects and replay authorization.

## Goals / Non-Goals

**Goals**

- Recover a committed response under the original key, with one journal and one balance effect per account.
- Recheck funds after a rejected request and recheck authorization before revealing a committed response.
- Keep existing business-reference uniqueness, preserve legacy history, and verify the transfer HTTP activation gate.

**Non-goals**

Replay of failed outcomes, time-limited keys, byte-for-byte response reproduction, keys shared across operations, reversals, external transfers, and payment idempotency.

## Decisions

1. **Validate two identifiers at the correct boundaries.** The body `reference` remains a UUID business identifier. `Idempotency-Key` is a distinct UUID for the create request. Require exactly one value in standard hyphenated UUID syntax and accept either letter case. Reject missing, repeated, comma-joined, or malformed headers with `400` at the HTTP adapter before a transfer transaction opens. Obtain the actor from the verified JWT. Neither identifier grants access.

2. **Fingerprint canonical fields.** Version 1 hashes an explicitly encoded sequence of source UUID, destination UUID, exact minor units, currency code, and business reference using SHA-256. Encode UUIDs in network byte order, encode minor units as a signed eight-byte big-endian integer, and encode the three-letter currency as ASCII. Use a fixed field order. Store the fingerprint and its version together. Resolve existing bindings with the version they were written under and keep that encoder available for their lifetime. Equivalent decimal spellings such as `10.0` and `10.00` EUR produce the same minor units and fingerprint.

3. **Keep the replay record on the transfer row.** A forward migration adds the key, fingerprint and version, immutable HTTP status, original relative `Location`, and original JSON body. Use a JSON object in PostgreSQL `jsonb` and preserve amount and timestamp strings. Require an all-or-none replay record with a database check. Leave pre-upgrade rows without replay data and retain their existing business-reference uniqueness. A unique index on initiating customer and non-null key scopes the key to transfer creation because this table represents that operation. There is no expiry or replacement path for successful bindings. Preserve V5, the reciprocal journal constraints, and append-only guards.

4. **Use one attempt and one provisional insert.** Keep the Phase 3.5 order and retry boundary. After locking the requested Account pair and checking source ownership, look up the key and business reference together in the caller's scope. Give a key match precedence and recheck access to the original source before disclosing its result. Resolve either match before current debit eligibility or balance checks. On a miss, validate new-transfer eligibility. Allocate the transfer ID and timestamps, build the response snapshot, and insert the transfer row with both uniqueness constraints in force. Ledger then posts and seals in the same transaction. An insufficient-funds exception rolls back the provisional row, leaving no binding to consume. A later request re-evaluates current funds. No intermediate claim or snapshot becomes durable independently of the transfer.

5. **Resolve collisions and return the committed result.** A pre-read cannot arbitrate races across different account pairs. If the insert reports a uniqueness conflict, repeat the combined lookup in a fresh Read Committed statement. This avoids classifying the key and reference from different snapshots. Use the same key-first precedence. An authorized fingerprint match returns the stored result. A matched key with changed fields returns a safe key-mismatch `409`. A new key reusing a known business reference yields a distinct business-reference `409`, including for legacy transfers. Unexpected unique collisions with neither lookup present surface as integrity failures. Only return the snapshot after commit. The first response and every replay use its status, location, and JSON values. On replay, add `Idempotency-Replayed: true`. JSON property order and whitespace may vary. A blocked account can still replay if scope and access to the original source remain valid. Current debit eligibility and funds matter only for a new attempt. [PostgreSQL Read Committed](https://www.postgresql.org/docs/17/transaction-iso.html#XACT-READ-COMMITTED)

6. **Keep access checks and propose explicit activation.** Use one rollout setting for MVC and Security, with the test profile enabled for integration checks and non-test environments disabled by default. Allow an explicitly enabled environment only after Phase 3.5 and 3.6 evidence passes. Preserve customer scope, source ownership, and detail/history visibility. Keep synthetic credentials limited to existing local/test profiles. Ordinary deployment profiles continue to use their configured issuer and audience. Treat the activation setting and rollout scope as part of this design review.

## Risks / Trade-offs

- A durable snapshot adds storage per committed transfer. It preserves original values if the current DTO changes. A separate table would isolate HTTP data but add a relationship and an extra write to the same transaction.
- Replay requires the original key and the same canonical command. A new key never recovers an old reference. Preserve that distinction in the OpenAPI contract and error types. An unknown commit outcome still requires a client retry with the original key.
- Preserve the original encoder and snapshot format for existing rows as new request versions appear. Keep exact minor-unit arithmetic and the journal seal unchanged. A replay has no financial writes.
- On a confirmed transient abort, Phase 3.5 starts a fresh attempt after rollback. Its next lookup may observe a competing success. Excluded errors retain the current non-retry behavior.

## Verification and learning

Use PostgreSQL transactions and barriers to prove same-key and different-key race outcomes, rollback of the provisional row and journal effects, reference behavior for legacy rows, and success after funding an initially insufficient account. Check exact replay fields, stored fingerprint version, authorization, HTTP validation before transaction entry, lifetime retention, and route activation in HTTP tests. Reconcile booked projections with sealed postings and rerun the Phase 3.5 rollback and deadlock checks. Validate OpenSpec and run the complete build.

After implementation, record a focused ADR and cross-link ADRs 0009 and 0010. Add a learning guide covering Kotlin boundaries, canonical Money, PostgreSQL uniqueness and rollback, Spring MVC replay, and exercises. Learning progress requires separate learner evidence.
