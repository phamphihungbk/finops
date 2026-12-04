# Phase 5.1 — Payment domain and state machine

Learner evidence is pending.

## Walkthrough

- [PaymentService](../../src/main/kotlin/com/finops/payment/PaymentService.kt) uses Account's ownership lookup and exact Money. It commits an intent with two identifiers. Account activity and amount available for reservation are later concerns.
- [Payment observations](../../src/main/kotlin/com/finops/payment/PaymentIntent.kt) distinguish a revisioned provider snapshot from a local attempt that timed out. An evidence result does not advance the local financial lifecycle.
- [V13](../../src/main/resources/db/migration/V13__payment_state_machine.sql) owns the transition decision under a row lock. Snapshot identity and no-op classification precede expected-version enforcement for accepted writes. Role grants keep updates behind the guarded function.
- [Simulator](../../src/main/kotlin/com/finops/payment/internal/SimulatedPaymentProvider.kt) binds an intent before execution. Status reads expose the difference between the two timeout paths without changing evidence. An explicit step advances pending to a terminal outcome.

## Exercises

1. Run the Payment PostgreSQL tests and inspect the row before and after a duplicate snapshot with a stale version. Explain why the version and modification timestamp stay intact.
2. Trace the two-session test at the payment row lock. Use an independent session to identify the blocker. Explain which inputs the losing writer must reevaluate when it sees the committed version.
3. Run the simulator timeout tests. Write down what FinOps observes and what the simulator knows in each case. Try changing the beneficiary on a request that timed out before execution.
4. Step through the pending simulator case. Retain the first snapshot, advance explicitly, then deliver those observations in reverse order. Identify the point where a later phase would reserve or settle funds.

## Knowledge check

1. Why are the local payment ID and provider request ID distinct?
2. What does an ambiguous response establish about provider execution?
3. What differs between an exact duplicate and a terminal outcome returned at a different revision?
4. How can an exact duplicate succeed when the expected payment version is stale?
5. Why does Payment check owner and currency at creation and defer activity and funds checks?
6. What must commit with a local settlement before its lifecycle can advance?
7. Why is the database role unable to set `SUBMISSION_STARTED` directly?
8. What state survives restarting the Payment process independently of the simulator?
