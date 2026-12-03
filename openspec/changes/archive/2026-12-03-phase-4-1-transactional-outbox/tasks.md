# Phase 4.1 tasks

Implementation starts after explicit human approval of the [design](design.md). The [delta](specs/transactional-outbox/spec.md) defines acceptance.

## 1. Atomic recording and cutover

- [x] 1.1 Add the Flyway migration for typed events, the immutable expected event ID, reciprocal constraints, and pending delivery defaults. Verify with permitted PostgreSQL SQL that a valid pair commits and that absent, orphaned, duplicate, or mismatched events fail, including wrong transfer, event ID, type, version, or completion time. Verify complete rollback from an independent session.
- [x] 1.2 Wire Transfer to the transaction-required Outbox append API on the new-write branch. Verify one event with the five agreed fields and the matching transfer completion time. Verify no event on rejection, replay, funding, or reversal. Extend the Modulith dependency checks to expose the append boundary and keep persistence internal.
- [x] 1.3 Add PostgreSQL faults at event insertion and after a pending event is written. Verify unchanged committed snapshots after failure, and exactly one transfer, journal, and event after a successful confirmed-abort retry. Keep existing balance reconstruction and replay checks.
- [x] 1.4 Exercise the pre-outbox schema upgrade using committed transfers with and without replay bindings. Verify preserved history, historical replay with no event, rejection of late event insertion for pre-cutover transfers, and mandatory event linkage for a newly inserted backdated transfer. Document the pause, drain, migration, grants, verification, and resume sequence and verify the old-writer failure case.

## 2. Guarded claims and acknowledgments

- [x] 2.1 Implement bounded, ordered claims and expiry-only recovery in PostgreSQL. Verify the inclusive input bounds and invalid inputs with no mutations, empty batches, tie-breaking by event ID, disjoint barrier-controlled claims, skipped locks, and exclusion of same-transaction and other uncommitted inserts. Verify that reclaim keeps the event ID and contents while replacing the token.
- [x] 2.2 Implement acknowledgment under the event row lock using database time. Verify acknowledgment before expiry, rejection at or after expiry with no reclaimer, a late acknowledgment that waits for the row lock, rejection of superseded tokens, and repeated acknowledgments returning `NOT_CURRENT_CLAIM`. Verify retained acknowledged events, a cleared lease, and exclusion from later claims.
- [x] 2.3 Add the runtime grant script and exercise it using a dedicated non-owning PostgreSQL test role. Verify append with metadata defaults, guarded worker operations, and denial of direct updates, deletes, truncation, and insertion of privileged delivery metadata. Verify that `PUBLIC` cannot execute the guarded functions.
- [x] 2.4 Implement application worker entry points that reject ambient transactions and each own a short Read Committed transaction. Verify no success is reported on commit failure and confirm claim and acknowledgment results through an independent connection after successful returns. Run explicit test workers and verify that normal application startup creates no production poller or broker traffic. Document the worker transaction boundaries and lease outcomes.

## 3. Integrated evidence and handoff

- [x] 3.1 Run focused outbox and transfer tests, the complete Gradle build, and strict OpenSpec validation. Record actual results, the mapping to every acceptance scenario, PostgreSQL and JVM versions, any environment blockers, and verification limits in the phase and progress records.
- [x] 3.2 Record the outbox decision in an ADR linked from ADR 0003. Verify consistency with the accepted transfer ADRs, architecture, and the financial invariants. Add the learning walkthrough, exercises, and unanswered knowledge check covering transaction ownership, mutual constraints, claims, lease fencing, and delivery limits. Mark learning complete only upon learner evidence.

## Workflow follow-up

- Present implementation and acceptance evidence for explicit human archive approval. After approval, sync the delta to the canonical spec, archive the change, and verify both.
