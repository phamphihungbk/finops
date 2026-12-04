# Phase 5.4 learning — Payment settlement and reversals

Learner evidence is pending. See the [phase record](../phases/5.4.md).

## Walkthrough

1. Trace [PaymentSettlementService](../../src/main/kotlin/com/finops/payment/internal/settlement/PaymentSettlementService.kt) through Ledger's application API. Identify the point where a financial attempt starts and where a replay returns a durable receipt.
2. In [V16](../../src/main/resources/db/migration/V16__payment_settlement_and_reversals.sql), compare the EUR settlement debit and credit, rejection release, and exact inverse journal. Follow both directions of each deferred link.
3. Compare [PaymentReversalLookup](../../src/main/kotlin/com/finops/payment/internal/settlement/PaymentReversalLookup.kt) with local apply. Explain why the original simulator pin is needed for evidence acquisition and why local apply can run after that process disappears.
4. Read the [retry tests](../../src/test/kotlin/com/finops/payment/PaymentEffectRetryTest.kt) and [range tests](../../src/test/kotlin/com/finops/payment/PaymentReversalIntegrationTest.kt). Trace financial effects that never committed versus a committed result whose response was lost.

## Exercises

- Run `./gradlew test --tests '*PaymentSettlementIntegrationTest'`. Compare booked and available funds before and after each outcome. Explain the behavior when another hold survives settlement.
- Extend a negative SQL case in [PaymentEffectDatabaseTest](../../src/test/kotlin/com/finops/payment/PaymentEffectDatabaseTest.kt) with a wrong journal correlation. Observe which error occurs at commit and inspect the state from an independent SQL session.
- Use the [reversal lookup test process](../../src/test/kotlin/com/finops/payment/PaymentReversalLookupTest.kt) to pause the response. Attempt to lock Account, balance, and Payment rows from another session while HTTP is waiting. Explain why those locks are available.
- Reproduce a reversal range failure. Inspect the confirmation, original settlement, and applied reversal records before and after. Identify what a later retry can reuse.
- Compare a confirmed abort with a lost commit response. Record distinct PostgreSQL transaction IDs and identify when a retry becomes authorized.

## Knowledge check

1. Why does settlement leave availability unchanged when it consumes the full hold?
2. Which accounts receive the settlement and reversal legs, and why?
3. What makes a settlement or reversal journal incapable of committing on its own?
4. Which identity and version checks happen before the first financial application? What changes on a duplicate?
5. Why does a blocked account still receive a reversal credit?
6. Which effect survives a failed reversal apply, and why?
7. How do you distinguish a retryable database abort from uncertainty about a commit?
