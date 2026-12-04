# ADR 0018 — Simulated provider integration

Accepted after explicit Phase 5.3 design approval. Archive approval was received on 2026-12-04. See the [OpenSpec design](../../openspec/changes/archive/2026-12-04-phase-5-3-simulated-provider-integration/design.md).

## Commit before HTTP

An admitted internal Payment invocation verifies ownership and pins a reachable simulator. It starts with a short Read Committed transaction taking Account → Ledger balance → Payment locks. V15 verifies the active account and matching hold. It commits `SUBMISSION_STARTED`, the simulator ID, the first local attempt, and a hash of the invocation fence. Only the winner with a confirmed commit can send and allocate retries. The raw fence is held in memory. A repeated start cannot recover a dispatched or potentially dispatched request. [V15](../../src/main/resources/db/migration/V15__simulated_provider_submission.sql) · [Runtime grants](../../scripts/grant-provider-submission-runtime.sql)

## Identity, bounds, and evidence

The separate process authenticates v1 identity, submit, and status. Each process starts with a new UUID. Submit and status reject a mismatched pin before operating on state. The provider request ID and intent stay stable. An unresolved hold remains active even when the pinned process disappears.

A fail-fast per-instance limit bounds active work. A monotonic deadline governs HTTP and retries. Caller cancellation terminates further dispatch. A cancellation after handoff is ambiguous unless a valid response is available. The application records a validated snapshot or allocated ambiguity in a separate short transaction. A storage failure never causes another send. Observability uses bounded outcome names without raw responses or credentials. [Coordinator](../../src/main/kotlin/com/finops/payment/internal/provider/PaymentSubmissionService.kt) · [HTTP adapter](../../src/main/kotlin/com/finops/payment/internal/provider/SimulatorHttpClient.kt)

Use a cancellable Java 21 HTTP client and thread-bound JDBC. Provider deadlines and JDBC evidence timeouts are separate. No coroutine runtime dependency is needed. Provider state is process-local, and a replacement cannot report the fate of operations in its predecessor. Phase 5.4 owns settlement and Phase 5.5 owns durable recovery.

## Activation and rollback

Use the [Phase 5.3 runbook](../phases/5.3.md#local-activation-and-rollback). Rollback disables new dispatch and preserves all durable metadata and active holds.

[ADR 0019](0019-payment-settlement-and-reversals.md) applies these boundaries to settlement, rejection release, and confirmed reversals.

[ADR 0020](0020-payment-outcome-recovery.md) records the durable outcome and reversal recovery boundary.

[ADR 0021](0021-payment-reconciliation.md) records the reconciliation evidence and operator boundary.
