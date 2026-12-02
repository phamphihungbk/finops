# Phase 3.6 tasks

Implementation starts after explicit human approval of the [design](design.md). Archive requires separate human review after verification.

## 1. Persistence and orchestration

- [x] 1.1 Add a forward Flyway migration for immutable success replay data, all-or-none constraints, and customer-scoped key uniqueness. Verify V5 upgrades preserve legacy rows, reference protection, ledger constraints, and runtime privileges. Regenerate jOOQ.
- [x] 1.2 Implement UUID key handling and the versioned canonical fingerprint for exact amount, currency, both account IDs, and business reference. Add fixtures for stable encoding, distinct identity fields, and equivalent decimal spellings.
- [x] 1.3 Persist the original status, location, and JSON response with the provisional transfer. Return it after the same transaction commits. Keep Ledger posting, ordered locks, and Phase 3.5 retries.
- [x] 1.4 Resolve key and business-reference collisions using one caller-scoped lookup with key precedence, refreshing it after a losing insert. Recheck authorization before returning a replay. Cover matching and changed payloads and legacy references.

## 2. PostgreSQL and HTTP verification

- [x] 2.1 Use real PostgreSQL and barriers to verify matching requests, changed payloads, different keys with the same business reference, and independent customers sharing a key. Assert exactly one journal and projection effect for each successful logical transfer.
- [x] 2.2 Verify post-seal rollback, insufficient funds followed by funding and successful same-key retry, response lost after commit, a later replay with no expiry, and retry races during Phase 3.5 recovery. Reconcile balances independently.
- [x] 2.3 Verify HTTP rejects absent, repeated, comma-joined, and malformed UUID headers before transaction entry. Check distinct sanitized conflict problems, original `201` and `Location`, JSON field equality, and the replay-only marker.
- [x] 2.4 Verify customer scope, source ownership, cross-customer isolation, replay after blocking with ownership intact, and unchanged detail and history visibility. Validate behavior in existing test and explicitly enabled profile configurations.
- [x] 2.5 Verify ownership, validation, atomic posting, concurrency, and replay before enabling the authorized routes through the approved rollout setting. Prove non-test defaults deny the routes, explicit activation respects all security rules, and the test profile remains usable.

## 3. Evidence and handoff

- [x] 3.1 Record the approved design in an ADR. Cross-link ADRs 0009 and 0010 and update the API, phase, architecture, invariant, and implementation-progress documentation.
- [x] 3.2 Run focused tests, strict OpenSpec validation, and the full Gradle build. Record actual acceptance results and verification limits.
- [x] 3.3 Add the guided source walkthrough, Kotlin/JVM, Spring, PostgreSQL and financial topics, exercises, and unanswered interview questions. Keep learning status separate.
- [x] 3.4 Present implementation, invariant evidence, and ADR alignment. Record human archive approval before running the archive workflow.

The user explicitly approved archiving Phase 3.6 on 2026-12-02 after the implementation, invariant evidence, and ADR alignment were presented.
