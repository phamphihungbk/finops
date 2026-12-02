# Phase 3.5 tasks

Implementation starts only after explicit human approval of the [design](design.md). Archive requires separate review after verification.

## 1. Locking and retry policy

- [x] 1.1 Audit and enforce the approved lock order across Account lifecycle, trusted funding, and transfers. Keep Ledger as the only posting and projection owner.
- [x] 1.2 Add the bounded transfer retry around the existing transaction template. Preserve the command, actor, reference, and exception cause. Use fresh transactions and wait outside them.
- [x] 1.3 Verify SQLSTATE classification, commit-phase aborts, maximum attempts, interruption, business outcomes, and exclusion of lock timeouts, integrity errors, and ambiguous connection failures.

## 2. PostgreSQL verification

- [x] 2.1 Build an isolated two-transaction lost-update experiment. Compare the chosen row locks with optimistic version checks, conditional updates, and PostgreSQL isolation alternatives. Keep comparison paths in test or learning material.
- [x] 2.2 Cover competing debits, opposite directions, lifecycle-before-transfer, and concurrent funding. Use barriers and lock observation, and assert committed state from an independent transaction.
- [x] 2.3 Reproduce a real deadlock in a disposable database. Prove a new transaction can commit after the first rolls back, and separately test serialization abort handling, changed eligibility, attempt exhaustion, and a competing same-reference submission.
- [x] 2.4 Reconstruct projections from sealed postings and assert conservation, nonnegative customer balances, exact journal linkage, and one effect per actor/reference. Verify test-profile HTTP errors and the normal-profile denial.

## 3. Evidence and handoff

- [x] 3.1 Run focused tests, strict OpenSpec validation, and the complete Gradle build. Record commands, observed outcomes, and verification limits.
- [x] 3.2 Create the approved concurrency ADR and cross-link related decisions and the requirement evidence. Update phase and implementation progress with the actual outcome.
- [x] 3.3 Add the learning objectives, guided source walkthrough, Kotlin/JVM, Spring, PostgreSQL, and accounting topics, exercises, and unanswered interview questions. Keep learning status separate.
- [x] 3.4 Present implementation, invariant evidence, and ADR alignment. Record the human review and archive approval before running the archive workflow.

The user explicitly approved archiving Phase 3.5 on 2026-12-02 after the implementation, invariant evidence, and ADR alignment were presented.
