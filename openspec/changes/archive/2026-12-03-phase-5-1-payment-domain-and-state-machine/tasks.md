# Phase 5.1 tasks

Implementation requires explicit approval of the [design](design.md). The [payment state machine delta](specs/payment-state-machine/spec.md) defines acceptance.

## 1. Payment intent and database boundaries

- [x] 1.1 Add immutable Payment domain types, sealed inputs and outcomes, and the internal create entry point using Account ownership and Shared Money. Verify valid exact EUR amounts, nonblank opaque references, owned inactive accounts, foreign or missing accounts, and wrong currency or invalid amounts. Update the Payment module ownership and dependency view against the public APIs.
- [x] 1.2 Add the forward Flyway migration and guarded creation grants. Verify in real PostgreSQL that intent, provider request ID, lifecycle, timestamps, and version commit together. Reject invalid shapes and duplicate provider request IDs. Verify an existing schema upgrades without changing financial history and that the ordinary role cannot create a pre-submitted intent by direct SQL. Update the database relationship diagram against the migration and grants.

## 2. Guarded lifecycle, evidence, and ambiguity

- [x] 2.1 Add the guarded transition operation and Kotlin result mappings. Exercise all legal and illegal state/input combinations, including pre-submission input, confirmed success and rejection without a local financial effect, and malformed, mismatched, or out-of-order snapshots. Verify duplicate precedence over stale expected versions and conflicts for terminal results reissued at different revisions. Compare the entire row, timestamps, and version before and after each rejected input.
- [x] 2.2 Record the latest ambiguous observation by local attempt number. Verify first and newer timeouts, an explicit `Pending` snapshot followed by timeout, a timeout after terminal evidence, and exact or older timeouts. Verify evidence, lifecycle, and financial state remain intact. Update the payment workflow and evidence boundary diagrams to match the verified transitions.
- [x] 2.3 Verify the restricted PostgreSQL role can execute the approved guarded paths and cannot directly update payment rows. Use independent PostgreSQL sessions and barriers to prove at most one update advances a given version, a no-op remains a no-op with a stale version, and failure after a provisional update leaves no durable row change. Verify the runtime has no path to set `SUBMISSION_STARTED`, while test fixtures can seed it without running holds or dispatch.

## 3. Provider contract and deterministic simulator

- [x] 3.1 Implement typed in-memory binding and explicit scripts. Verify known pending, success, and rejection snapshots; stable revisions on reads and repeat submissions; explicit pending advancement; first binding before execution; changed intent rejection before and after execution; and concurrent matching submissions yielding one operation per key.
- [x] 3.2 Drive matching timeouts before and after execution without real clocks. Verify both observations are identical and carry no provider revision, direct lookup distinguishes the stored provider states, and a matching pre-execution retry can execute once. Exercise simulator snapshots against the guarded persistence path with reordered delivery and verify restart of the local Payment process can reload its PostgreSQL intent and evidence.

## 4. Verification and review evidence

- [x] 4.1 Run focused simulator, state transition, PostgreSQL, and Modulith checks and the complete Gradle build. Record observed results, limitations, and acceptance evidence in the phase and progress records. Compare independent Account, Ledger, Transfer, and Outbox snapshots before and after representative Payment operations and confirm no payment HTTP or dispatch entry points are activated.
- [x] 4.2 Record a payment state machine ADR linked from ADR 0003. Verify affected architecture prose and diagrams against final code, permissions, and tests, then render the changed Mermaid diagrams and resolve local links. Add the Phase 5.1 learning walkthrough, exercises, and unanswered knowledge check while keeping learner evidence pending.

## Acceptance coverage

| Delta requirement | Checks |
| --- | --- |
| Payment creation persists an immutable authorized intent | 1.1, 1.2, 4.1 |
| Payment lifecycle is distinct from provider evidence | 2.1, 2.2, 2.3, 4.1 |
| PostgreSQL guards payment transitions | 1.2, 2.3 |
| Provider snapshots are matched and ordered before application | 2.1, 2.3, 3.2 |
| Ambiguity is a separate submission observation | 2.2, 3.2 |
| The simulator associates one intent with each provider request ID | 3.1, 3.2 |
| The simulator exposes deterministic evidence and ambiguous observations | 3.1, 3.2 |

## Archive review

- Human archive approval received on 2026-12-03. All nine implementation tasks were complete.
- The [acceptance evidence](../../../../docs/phases/5.1.md#acceptance-evidence) maps all 23 scenarios. The pre-archive rerun passed 22 tests, including integration tests against PostgreSQL 17.12 and three Modulith checks. The implementation clean build passed 199 tests.
- Reviewed the [database relationships](../../../../docs/architecture.md), the [payment workflow](../../../../docs/architecture-workflows.md#payment-intent-and-provider-evidence), [V13](../../../../src/main/resources/db/migration/V13__payment_state_machine.sql), and the [runtime grants](../../../../scripts/grant-payment-runtime.sql). All ten architecture diagrams rendered.
- The [canonical payment state machine spec](../../../specs/payment-state-machine/spec.md) preserves all seven requirements and 23 scenarios. [ADR 0016](../../../../docs/adr/0016-payment-domain-and-state-machine.md) retains the accepted decisions. Learner evidence is pending.
