# Phase 6.1 — Reconciliation

Learner evidence pending. See the [learning workflow](workflow.md).

## Code walkthrough

- [Snapshot exporter](../../src/main/kotlin/com/finops/payment/internal/provider/SimulatorExports.kt) freezes request rows under a separate credential, binds cursors to a snapshot, and distinguishes provider coverage from the requested UTC window.
- [Import and replay](../../src/main/kotlin/com/finops/reconciliation/internal/Reconciliation.kt) orchestrates HTTP outside JDBC transactions. The [migration](../../src/main/resources/db/migration/V18__payment_reconciliation.sql) commits pages and checkpoints together, materializes internal facts with one statement, and records findings in evidence order.
- [Comparator](../../src/main/kotlin/com/finops/reconciliation/internal/Comparison.kt) matches stable identities and exact minor amounts. Provider evidence and local financial application answer separate questions.
- [Operator SQL](../../src/main/resources/db/migration/V19__reconciliation_operator.sql) owns duplicate-first command audit and guarded requeue. It binds the login, checks the case revision, and records the prior cycle with the queue change.

## Exercises

1. Run the cross-window exercise in the [export tests](../../src/test/kotlin/com/finops/payment/ReconciliationExportTest.kt). Move execution to the exact boundary and examine candidate membership and the saved key-response page. Identify the conditions for confirming absence.
2. Interrupt a run after one page in a disposable database. Read its checkpoint and resume before the provider snapshot expires. Repeat after expiry and account for what a later replay can and cannot reconstruct.
3. Compare the stored findings in the [overlapping capture tests](../../src/test/kotlin/com/finops/payment/ReconciliationFindingsTest.kt). Reverse the publication order and identify which capture facts determine the current state.
4. Use the [operator tests](../../src/test/kotlin/com/finops/payment/ReconciliationOperatorTest.kt) to trace a lost commit response. Inspect work, audit, and the saved command result from a second session.

## Knowledge check

1. When can an empty provider window prove that no record was present?
2. Which facts let reconciliation compare a local submission with a provider execution outside its window?
3. Why is source capture order different from run completion order?
4. Which transaction boundary makes page retries safe?
5. How does an authenticated export differ from verified Payment evidence?
6. Why check for an exact operator command before checking the revision?
