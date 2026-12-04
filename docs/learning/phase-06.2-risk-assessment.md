# Phase 6.2 learning — Risk assessment

Learner evidence pending.

## Walkthrough

- Read [TransferService](../../src/main/kotlin/com/finops/transfer/TransferService.kt) and [PaymentService](../../src/main/kotlin/com/finops/payment/PaymentService.kt) to find the preflight, the out-of-transaction HTTP call, and the recheck with financial locks. Trace how an exact replay can win even if the concurrently requested risk decision fails.
- Compare [RiskDecision](../../src/main/kotlin/com/finops/risk/RiskDecision.kt) and [V20](../../src/main/resources/db/migration/V20__risk_assessment.sql). Identify which bytes bind the command and which authenticate the decision. Trace how the application bearer and the signing key serve different parties.
- Read [RetryingTransaction](../../src/main/kotlin/com/finops/shared/RetryingTransaction.kt) and [RiskRetryTest](../../src/test/kotlin/com/finops/payment/RiskRetryTest.kt). Follow the Spring completion callback and locate the first place that can refresh an approval.
- Read the [role grants](../../scripts/grant-risk-runtime.sql) alongside [RiskGuardTest](../../src/test/kotlin/com/finops/payment/RiskGuardTest.kt). Identify who can mutate policy, who can verify approvals, and which audit fields survive those mutations.

## Exercises

1. Run `./gradlew test --tests '*RiskConcurrencyTest'`. Trace the advisory lock during the two UTC boundary exercises. Explain which test distinguishes admission time from commit time.
2. Run `./gradlew test --tests '*RiskRetryTest'`. Instrument the test with transaction IDs and inspect their statuses from the independent session. Identify when it is safe to request a new decision.
3. In an isolated database, compare the effective policy version with the version captured on an already committed charge. Lower the cap below accumulated usage and explain the result of a small fresh command.
4. Read the guard tests under the runtime and policy roles. In an isolated test run, design an exercise that proves a valid envelope cannot be moved to another operation. Identify each failure point and which state should remain unchanged.

## Knowledge check

1. Why does the customer/currency lock omit the budget day?
2. Which state determines whether the original approval can be retried after a transaction failure?
3. What does the PostgreSQL verifier trust when comparing a signed fingerprint to a staged transfer?
4. Which guarantees require the risk record and financial effect to share a commit?
5. How can revocation be immediate while already admitted work may still commit?
