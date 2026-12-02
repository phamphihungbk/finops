# Tasks

Start these tasks only after explicit human approval of the named change and design under [AGENTS.md](../../../../AGENTS.md). The [delta spec](specs/transfer-reversals/spec.md) defines the acceptance scenarios.

## 1. PostgreSQL and Ledger

- [x] 1.1 Add a new Flyway migration for the immutable reversal record, unique original link, admin request key, journal source, reciprocal deferred checks, and restricted grants. Verify fresh jOOQ generation and real PostgreSQL upgrade from V6 with an existing sealed transfer and replay binding. Under the runtime role, verify SQL rejects duplicate, orphan, mismatched and mutable records and permits valid assembly. Exercise missing, extra, and incorrect inverse posting lines.
- [x] 1.2 Add the Ledger inverse operation and verify exact original accounts, currency, and positive amounts with directions swapped. On PostgreSQL, verify both booked balances, independent projection reconstruction from sealed postings, unchanged original history, insufficient funds, and credit overflow. Verify the seal remains the projection writer.

## 2. Transfer orchestration and replay

- [x] 2.1 Enforce the locked account status and window checks in the owning transaction. Cover a missing original, either account blocked, and instants immediately before, at, and after the cutoff with a controllable clock. Use explicit PostgreSQL synchronization for a lifecycle change winning the account lock and a request that crosses the deadline while waiting.
- [x] 2.2 Verify two admins racing for one original and the same admin racing with matching submissions. Synchronize PostgreSQL sessions and assert one committed reversal, one inverse journal and the expected conflict or replay. Race reversal against a competing debit in both lock orderings and verify outcomes and projections from a separate session.
- [x] 2.3 Verify manual retry after insufficient funds with the same unbound key inside the original window, and rejection after the window. Inject a failure after seal and check from another PostgreSQL session that the reversal, binding, journal, postings, and both projections roll back. Verify the key can be used again.
- [x] 2.4 Verify success replay after a simulated lost response, after expiry or an account block, and with equivalent trimmed reasons. Cover a changed transfer or reason under the same admin key, a fresh key for a reversed transfer, and another admin using the same literal key. Check that conflicts do not bind keys or expose audit details.
- [x] 2.5 Verify whole-transaction retry after a confirmed PostgreSQL abort, with eligibility changing before the next attempt and with retry exhaustion. Verify no automatic retry after uncertain commit, lock timeout, or business rejection. Confirm the final committed effect independently.

## 3. API, access, and learning

- [x] 3.1 Add the reversal endpoint and OpenAPI contract. Verify test-profile activation and independent opt-in, valid admin submission, unauthorized submission and replay, missing admin identity, and invalid key and reason shapes before transaction start. Exercise blank and 250/251 character reasons after trimming and verify the reason and actor come from the correct sources.
- [x] 3.2 Extend existing participant detail and history. Verify both participants see the timestamp, unauthorized users see no record, audit actor and reason remain private, and redaction and pagination still work. Verify original transfer creation replay returns its original snapshot after reversal. Validate OpenAPI references.
- [x] 3.3 Record the approved reversal policy and implementation boundaries in an ADR and align the Phase 3.7 and financial invariant references. Add a learning guide with a transaction walkthrough, exercises, and knowledge checks. Verify local links and track learning evidence independently.

## 4. Integrated verification

- [x] 4.1 Run the applicable clean build, formatting, static analysis, Modulith, PostgreSQL integration, financial invariant and strict OpenSpec checks. Verify the packaged service denies the reversal endpoint by default and exercises an enabled endpoint with synthetic admin identity and restricted PostgreSQL grants. Record actual results, the scenario-to-evidence mapping, and limitations in implementation progress.
- [x] 4.2 Present the implementation and evidence for independent review, covering Kotlin, Spring, financial correctness, transactions, concurrency, failures, security, module boundaries, tests, and complexity. Give each finding a severity and source reference and distinguish confirmed defects from suggested improvements.

## Workflow follow-up

- Obtain explicit human review and approval before syncing the main spec or archiving the change.
