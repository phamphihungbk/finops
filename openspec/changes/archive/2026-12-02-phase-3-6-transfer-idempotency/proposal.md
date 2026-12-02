# Phase 3.6 — Transfer idempotency

**Status** — Design approved for implementation. Archived after separate human approval.

## Why

Today the initiating customer's business reference prevents a duplicate transfer, but a client that loses the committed `201` cannot recover the original POST response. Phase 3.5 verified atomic posting and retries after a confirmed database abort. Phase 3.6 adds safe client replay after an uncertain or lost response and defines the conditions for HTTP activation. See the [phase scope](../../../../docs/phases/3.6.md) and [Phase 3.5 evidence](../../../../docs/implementation-progress.md#phase-35-verification).

## What Changes

- Require exactly one UUID `Idempotency-Key` header for transfer creation. Keep the UUID body `reference` as the separate business identifier.
- Bind the key to one committed success per authenticated customer and operation. Persist a versioned canonical fingerprint and the original response with the immutable transfer row, journal, and balance changes.
- Replay the original `201`, `Location`, and JSON field values for an authorized matching request. Add `Idempotency-Replayed: true` only on replay. Keep the binding for the life of the transfer.
- Release the key when the transaction fails, including insufficient funds. Return distinct safe `409` problems for a key mismatch and reuse of a committed business reference with a different key.
- Enable the authorized transfer routes only where explicitly configured after the Phase 3.5 and 3.6 safeguards pass. Keep the test profile available for integration verification.
- Exclude reversals, payment idempotency, external transfers, replay of failed outcomes, and response-byte preservation.

## Capabilities

### New Capabilities

- `transfer-idempotency` covers the POST header contract, atomic success-only binding, authorization, conflicts, replay, and lifetime retention.

### Modified Capabilities

- `financial-concurrency` extends the existing retry-race scenario to cover replay and replaces the temporary test-only HTTP restriction with verified, authorized activation.

## Impact

Transfer orchestration and persistence, Spring MVC and route security, the [transfer OpenAPI contract](../../../../docs/api/transfers.openapi.yml), and a forward Flyway migration. Preserve legacy rows and their business-reference uniqueness. No new dependencies are proposed.

The affected [financial invariants](../../../../docs/financial-invariants.md) are atomic financial effects, one posting effect per operation, and authorization on replay. Ledger ownership, exact Money, balanced immutable postings, projection consistency, and the Phase 3.5 lock and retry protocol remain design constraints.
