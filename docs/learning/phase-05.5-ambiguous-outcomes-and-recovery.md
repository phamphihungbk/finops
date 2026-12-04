# Phase 5.5 — Ambiguous outcomes and recovery

Learner evidence pending. See the [learning workflow](workflow.md).

## Code walkthrough

- [Submission coordinator](../../src/main/kotlin/com/finops/payment/internal/provider/PaymentSubmissionService.kt) keeps the live invocation deadline on a monotonic clock. The guarded start writes an independent PostgreSQL wall-clock dispatch deadline. The original invocation closes it on exit with the same fence that authorizes live attempt allocation.
- [Recovery store](../../src/main/kotlin/com/finops/payment/internal/recovery/RecoveryStore.kt) owns short Read Committed transactions. The worker gets a claim only after the method returns from commit and transaction cleanup. The guarded operations distinguish attempt charging from timely use of the token.
- [Recovery worker](../../src/main/kotlin/com/finops/payment/internal/recovery/PaymentRecoveryWorker.kt) has a status-only adapter dependency. It prefers durable outcomes and uses remaining lease time to bound calls. The provider comparison is bound to the immutable request and intent.
- [V17](../../src/main/resources/db/migration/V17__payment_recovery.sql) checks claim currency before mutating, checks again before completion, and defers the final time check. Evidence commits separately. Work completion shares the V16 financial commit and reuses the saved result when explicit apply wins.
- [Evidence and apply tests](../../src/test/kotlin/com/finops/payment/PaymentRecoveryWorkerTest.kt) use a separate HTTP process and an independent PostgreSQL session. [Durability tests](../../src/test/kotlin/com/finops/payment/PaymentRecoveryDurabilityTest.kt) inspect committed scheduling through worker replacement.

## Exercises

1. Compare provider timeout before execution with a lost response after execution by running the focused worker tests. Locate the first durable fact that distinguishes the paths. Explain what held funds can safely do in each state.
2. Change only local test timing and observe takeover when the due time precedes expiry and when expiry precedes the due time. Record which clock and query make the decision. Explain why the replacement must get a new token.
3. Trace the apply rollback and lost-commit-response cases in the [apply tests](../../src/test/kotlin/com/finops/payment/PaymentRecoveryApplyTest.kt). Inspect evidence, hold, and journal from a second session. Describe what a later worker may infer from each snapshot.
4. Read the [diagnostics grants](../../scripts/grant-payment-recovery-diagnostics.sql) and try the runbook query on a disposable database. List the minimum information an operator would need to investigate a pin mismatch and identify which data the view intentionally restricts.

## Knowledge check

1. Why can a committed start and a committed claim each be insufficient proof that an HTTP call occurred?
2. Which invariants depend on database time and which depend on a monotonic invocation deadline?
3. How does a lagging status response race with separately committed newer Payment evidence?
4. Which transaction boundary lets a worker preserve evidence after financial apply rolls back?
5. What can a successor safely do after the original worker loses the apply commit response?
6. What is the effect of enabling local apply while provider HTTP is disabled?
7. How do lock order and fenced completion prevent interference with authorized explicit apply?
8. Which evidence would convince you that a cutover preserved every legacy hold?
