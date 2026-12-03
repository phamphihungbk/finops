# Phase 3.8 design

**Status** — Implementation approved on 2026-12-03. Archive approved on 2026-12-03.

## Context

The [funding suite](../../../../src/test/kotlin/com/finops/ledger/internal/BalanceProjectionIntegrationTest.kt) generates synthetic credits. The [transfer suite](../../../../src/test/kotlin/com/finops/transfer/TransferIntegrationTest.kt) generates transfers between two funded accounts and compares their projections with sealed postings. The [reversal suite](../../../../src/test/kotlin/com/finops/transfer/TransferReversalIntegrationTest.kt) verifies inverse linkage, contention in both spend-versus-reversal orders, and rollback. Preserve those focused regressions. [ADR 0010](../../../../docs/adr/0010-postgresql-transfer-concurrency.md), [ADR 0011](../../../../docs/adr/0011-transfer-idempotent-replay.md), and [ADR 0012](../../../../docs/adr/0012-transfer-reversals.md) define the production boundaries this suite exercises.

## Goals / Non-Goals

**Goals**

- Validate mixed committed histories with independent oracles on real PostgreSQL.
- Prove that selected contention schedules and write failures preserve balances, history, and one effect per operation.
- Keep failures reproducible and small enough to diagnose.

**Non-goals**

Financial behavior, security policy, production schema, dependency, and API changes. No workload benchmarking, live issuer tests, network fault simulation, reservations, outbox, payments, or extra account currencies.

## Decisions

1. **Generate reproducible commands, not expected outcomes from the service.** Use existing Kotest property tooling with a bounded set of fixed seeds. Start from known fixtures with at least three customer accounts and use logical handles for accounts, references, keys, and original transfers. Include funding, successful and rejected transfers and reversals, and repeated or conflicting requests. Ensure a known seed or a targeted prefix exercises each required outcome. Generate all decision inputs, including logical time for reversal eligibility. Use fresh fixture state for every sample and shrink attempt so a failed run can be replayed independently. Report the seed, operation index, and logical trace on failure. Shrink the history while keeping useful references to prior operations.
2. **Use two independent checks.** Advance a small, test-only model from commands and modeled eligibility. Use exact minor units with wide totals. Predict balances and successful operation identities before comparing with service results. Separately query raw sealed journal rows and derive debit and credit totals by journal and currency, then compute credit-minus-debit for customer liabilities and debit-minus-credit for shared cash. Compare with stored projections, including zero accounts and missing rows. Verify expected operation-to-journal links, exact inverse lines, replay identity, and immutable originals. Avoid production Money helpers, posting builders, projection writers, and the reconstruction view as sources of expected results. Include negative controls for an inconsistent projection and a balanced but incorrect effect that the command model must catch.
3. **Observe one committed snapshot.** Run each financial writer through its real application entry point and preserve the Account-then-Ledger lock order, Spring transaction ownership, source and admin authorization, and PostgreSQL enforcement. Use separate worker transactions. Observe state from another connection in a single read-only Repeatable Read transaction after a command or after all workers in a scheduled wave finish. Reconcile all affected rows. Establish a clean database fixture or an explicit shared-cash baseline with isolated operation identifiers and no unrelated writers.
4. **Control only the concurrency needed for evidence.** Prefer named barriers and PostgreSQL lock observations over sleeps. Use bounded waits, release blockers during cleanup, and record observed order. Start with a mixed contention schedule that places funding and recipient spending around reversal. Choose initial balances so at least one result depends on order. Add a retry and duplicate contention schedule. Compare outcomes, counts, and balances against a legal serial order allowed by the observed barriers. Reuse the focused tests for the full matrix of earlier races.
5. **Observe rollback after meaningful writes.** Use test-only fault injection at posting assembly and after seal before commit. Compare before and after snapshots of operation rows, active replay bindings, journals, postings, and projections. Validate one successful eligible retry and no effects from the failed attempt. Clean up fault hooks even on failure. Follow [ADR 0010](../../../../docs/adr/0010-postgresql-transfer-concurrency.md) for confirmed-abort retries. A genuine ambiguous network outcome is outside this phase.

## Risks / Trade-offs

- Broad random concurrency is hard to reproduce and shrink. Seeded sequential histories and explicit concurrent schedules serve different purposes and can be verified separately.
- A balance-only oracle can accept a wrong but balanced journal. Compare independent expectations for amounts, currencies, participants, linkage, and effect counts. Use wide sums so overflows in the check cannot hide bad state.
- The system cash row is shared. Scope checks or isolate fixtures so unrelated commits cannot change the measured funding delta.
- More seeds and fresh fixtures add runtime. Start with bounded runs and name any observed limitations. Do not infer coverage from iteration count alone.

## Verification and learning

Run the focused invariant suites and the complete Gradle build using the existing disposable PostgreSQL setup. Verify strict OpenSpec validation and record the actual commands and results. Link the evidence to the financial invariants and the existing ADRs. A new accepted architecture ADR is unnecessary unless verification reveals a material design change. Add a learning guide on Kotest seeds and shrinking, exact arithmetic, independent accounting oracles, and PostgreSQL schedules. Track learner evidence independently.
