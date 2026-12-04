# ADR 0011 — Success-only transfer replay

Accepted after explicit Phase 3.6 design approval. The [OpenSpec design](../../openspec/changes/archive/2026-12-02-phase-3-6-transfer-idempotency/design.md) and [acceptance scenarios](../../openspec/changes/archive/2026-12-02-phase-3-6-transfer-idempotency/specs/transfer-idempotency/spec.md) define the change.

## Identity and record lifetime

Transfer creation requires one UUID in `Idempotency-Key`. The body `reference` remains unique by initiating customer for the business transfer. The request key is unique by initiating customer within transfer creation. After a successful commit, it is retained for the life of the immutable transfer. A new key with a committed business reference returns `409 conflicting-reference`. A changed request under the original key returns `409 idempotency-key-mismatch`. Legacy V5 rows have no replay binding and still protect their references.

Version 1 hashes the source UUID, destination UUID, exact minor units, three-letter ASCII currency, and business UUID in that order. UUID bits and signed minor units use big-endian encoding. Keep this encoder for existing bindings. A decimal spelling that parses to the same amount has the same fingerprint.

## Transaction and authorization

[V6](../../src/main/resources/db/migration/V6__transfer_idempotency.sql) adds an all-or-none replay record to the transfer row. It stores the key, versioned fingerprint, original HTTP status, original relative location, and JSON body. Transfer builds the snapshot before the provisional insert. It commits with the journal seal and balance effects. Rolling back after insufficient funds or a later write error releases the key. A repeat can recheck funds after a rejected attempt.

Transfer preserves the Account-then-Ledger ordering from [ADR 0010](0010-postgresql-transfer-concurrency.md). It checks the submitted source owner before looking up the key and reference in one statement. A key match takes precedence. Transfer verifies current access to the original source before disclosing the stored result. An authorized replay skips checks for new debit eligibility and current funds. After a losing insert, a fresh Read Committed lookup uses the same precedence. Ledger owns postings and projections, and the Phase 3.5 retry policy still requires confirmed rollback. An unknown commit outcome can be recovered by a client resubmitting its original key.

A separate replay table adds another write and relationship. Keeping the record on the transfer row gives it the existing append-only protection and makes success-only binding atomic. JSONB preserves values rather than byte order. The original response and replays preserve status, location, and JSON field values. Only replay adds `Idempotency-Replayed: true`.

## Rollout and limits

Both MVC and Security use `finops.transfers.enabled`. The test profile sets it to true. Other profiles default to denied and require explicit opt-in after acceptance checks. Customer scope, ownership checks, and existing issuer configuration are still required. No replay data is returned by transfer history.

The policy has no TTL and stores one response snapshot per committed transfer. It supports authorized internal transfer creation only. See the [API contract](../api/transfers.openapi.yml) and [verification record](../implementation-progress.md#phase-36-verification).

## Related decision

[ADR 0022](0022-risk-assessment.md) records how shared risk admission extends first authorization for transfers and payment reservations.
