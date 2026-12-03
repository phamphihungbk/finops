# Phase 3.8 tasks

Implementation starts after explicit human approval of the [design](design.md). Archive requires separate human review after verification.

## 1. Mixed histories and independent checks

- [x] 1.1 Set up isolated PostgreSQL fixtures, seeded mixed commands, logical identities and time, and replayable failure diagnostics. Cover funding, successful and rejected transfers and reversals, repeats, and conflicting requests. Verify fresh fixture state during shrinking.
- [x] 1.2 Implement the test-only command model and independent raw-posting reconstruction. Verify per-currency journal balance, exact inverse effects, immutable originals, shared cash, nonnegative deposits, and all affected projections within one committed snapshot.
- [x] 1.3 Run the mixed histories after each step and check exact operation, journal, posting, and replay counts. Demonstrate that the two checks catch a wrong projection and a balanced but wrong posting with a matching projection.

## 2. PostgreSQL schedules and rollback

- [x] 2.1 Coordinate funding, recipient spending, and reversal using named barriers and observed PostgreSQL waits. Compare the observed outcomes and final financial state with a legal serial order allowed by the schedule.
- [x] 2.2 Coordinate a retry and competing duplicate submission. Assert one financial effect, replay of the committed result when applicable, and independently reconstructed balances.
- [x] 2.3 Inject failures during assembly and after seal in mixed histories. Verify unchanged committed snapshots, including bindings and projections, then retry an eligible operation. Record failures with the phase, schedule, and observed barrier order.

## 3. Evidence and handoff

- [x] 3.1 Run focused tests, strict OpenSpec validation, and the complete Gradle build. Record actual commands, verified acceptance scenarios, reproducibility steps, and limitations in progress and the phase record.
- [x] 3.2 Link the evidence to the financial invariants and applicable accepted ADRs. Add a learning guide with a source walkthrough, Kotlin/JVM, Spring and PostgreSQL topics, accounting checks, exercises, and unanswered interview questions. Keep learning status separate.
- [x] 3.3 Present implementation and acceptance evidence. Record human archive approval before running the archive workflow. Approval received on 2026-12-03.
