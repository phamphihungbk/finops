# ADR 0012 — Full internal transfer reversals

The user approved the [Phase 3.7 design](../../openspec/changes/archive/2026-12-02-phase-3-7-transfer-reversals/design.md) before implementation and approved archive on 2026-12-02. The [canonical spec](../../openspec/specs/transfer-reversals/spec.md) records the verified behavior and acceptance scenarios.

## Authority and eligibility

The reversal endpoint requires the existing `accounts:admin` scope and a usable issuer and subject from the verified JWT. Spring Security and MVC use the independent `finops.transfers.reversals.enabled` flag. The test profile enables it. Other profiles require explicit opt-in. The immutable reversal row records the issuer, subject, and trimmed reason of 1–250 Unicode characters. Customer views expose only the reversal timestamp under the existing participant and redaction rules.

Transfer samples the clock after acquiring both Account locks. A new reversal requires both accounts to be active and must pass validation before the original recorded completion time plus seven elapsed days. It can be manually resubmitted within that window after an insufficient-funds rejection. Funds are rechecked every time.

## Durable effect and retry

[V7](../../src/main/resources/db/migration/V7__transfer_reversals.sql) adds a separate immutable reversal row with a unique original transfer ID. It links reciprocally to a sealed reversal journal, which PostgreSQL checks against the exact opposite of each original posting. The projection trigger continues to apply the effects of the seal. Ledger checks the original recipient's funds and the original sender's balance capacity while holding projection locks. Reusing the existing Account-then-Ledger order serializes reversals with transfers, funding, and lifecycle changes. The reversal row, postings, and balances share the same commit.

The reversal owns a Read Committed transaction and shares the confirmed-abort retry policy in [ADR 0010](0010-postgresql-transfer-concurrency.md). Rejections and rollback release any provisional request binding. A successful record binds the key in the authenticated admin's reversal scope. It stores a versioned digest of original transfer UUID and trimmed reason, plus the immutable fields of the success response. The same currently authorized admin can replay the response after expiry or a block. Changed input under that admin's key returns `idempotency-key-mismatch`. Other requests for the reversed original return `already-reversed`.

The original records and transfer creation replay stay immutable. Transfer detail and history join the current reversal timestamp in their existing read snapshot, so the participant view can reflect later events while the original success receipt remains stable. See [ADR 0009](0009-internal-transfer-transaction.md) and [ADR 0011](0011-transfer-idempotent-replay.md).

## Deployment

After V7, apply [reversal runtime grants](../../scripts/grant-transfer-reversal-runtime.sql) in addition to the existing grants, using the migration owner and a dedicated runtime role. Apply these grants before routing traffic to the new application version. Customer transfer detail and history read the reversal table even if the reversal endpoint is disabled. The operational rollback is to turn off new reversal submissions and retain the schema and audit history. The available-funds policy applies to booked balance today because reservations enter in Phase 5.2.
