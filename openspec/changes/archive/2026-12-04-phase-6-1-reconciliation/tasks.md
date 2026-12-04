# Phase 6.1 tasks

Implementation followed explicit human approval of the [design](design.md). Scenario IDs refer to the [payment reconciliation delta](specs/payment-reconciliation/spec.md).

## 1. Simulator export and coverage

- [x] 1.1 Add immutable first-execution timestamps, captured revisions, instance-bound manifests and stable page or key-request identities. Verify stable paging while execution and revisions change, cross-snapshot rejection, and original-execution scope over HTTP against a separate simulator JVM (RC-02 through RC-03).
- [x] 1.2 Add the export-only credential and bounded simulator snapshot lifetime and capacity. Verify real HTTP permission denials, original-pin or instance unavailability, and full-capacity and expiry behavior (RC-01, RC-04, RC-05). Update the system context diagram with the export trust boundary.
- [x] 1.3 Add manifest and terminal page verification and configurable limits for duration, page size, total imported records, and provider request timeout. Use the separate simulator JVM to distinguish a verified empty window, partial attestation, invalid or missing pages, and limit-triggered gaps (RC-06 through RC-09). Document the verified bounds, credential setup, and gap meanings in the phase runbook.

## 2. Durable captures and cross-window matching

- [x] 2.1 Add reconciliation-owned persistence for runs, provider pages, lookup results, coverage gaps, and checkpoints. Commit a page and its checkpoint atomically, serialize resume, and verify PostgreSQL rollback or uncertain commit, exact repeated page handling, changed contents, and restart or expiry during both import stages (RC-10 through RC-14). Update the PostgreSQL relationships diagram from the final schema.
- [x] 2.2 Add forward-only guarded Payment timing for immutable submission start and demonstrable dispatch end. Test start and close, expiry, boundary equality, legacy timing gaps, and revision updates without fabricated history (RC-15, RC-16, RC-18, RC-19, RC-21). Document legacy behavior in the cutover runbook.
- [x] 2.3 Materialize bounded consistent FinOps inputs including cross-window internal peers. Use saved local keys for bounded same-snapshot HTTP cross-window queries. Verify adjacent-window matches, complete and provisional absence on each side, and evidence changes concurrent with capture using independent PostgreSQL sessions and real simulator HTTP (RC-17 through RC-21). Document capture and coverage ordering in the reconciliation workflow diagram.
- [x] 2.4 Implement deterministic replay over the two frozen inputs, including the saved cross-window decisions and both capture timestamps. Test changed local state, simulator restart after capture, and fresh evaluation of late evidence (RC-22 through RC-24). Document replay and fresh-run commands and update the workflow diagram from the final behavior.

## 3. Comparisons and finding history

- [x] 3.1 Implement source duplicate reporting and classify exact terms, pending and terminal evidence lag, capture timing, incompatible revisions, and confirmed outcomes awaiting local apply. Test with actual simulator pages, a PostgreSQL capture, and isolated malformed-source fixtures (RC-25 through RC-30). Verify reporting leaves Payment evidence, holds, and sealed journals intact.
- [x] 3.2 Implement stable findings and append-only evidence-ordered transitions. Use concurrent PostgreSQL runs and explicit barriers to verify idempotence across overlapping windows, late completion, incomparable sources, incomplete coverage, and clearance or reopening on fresh comparable evidence (RC-31 through RC-34). Update the ownership and relationships diagrams with implemented finding and transition boundaries.

## 4. Operator actions and controlled requeue

- [x] 4.1 Add CLI inspection, execution, disposition, and requeue commands with distinct database privileges. Test the actual grants, authenticated audit attribution, permitted record detail, denied direct writes, operator-only execution, and acknowledgment or escalation that preserves finding state (RC-35, RC-36). Document roles and update the module and operator workflow diagrams.
- [x] 4.2 Implement duplicate-first disposition and requeue commands with exact UUID binding, expected revision, and atomic audit. Test exact retries, conflicting UUID reuse, concurrent commands, rollback, and lost commit response against real PostgreSQL (RC-37 through RC-39, RC-43).
- [x] 4.3 Implement guarded single-item requeue and bounded-cycle history. Check original eligibility, saved effects, and trusted evidence before resuming the existing recovery path. Verify exhaustion, original-pin failure, unresolved conflict, rollback, prior attempt preservation, and reversal using its stored confirmation (RC-40 through RC-44). Use booked and available balance reconstruction to verify untouched financial state during investigation or queue changes. Update the payment recovery workflow and financial invariants.
- [x] 4.4 Record the approved design in a new ADR and link ADRs 0003, 0015, 0018, 0019, and 0020. Verify the runbook against an isolated upgrade with representative V17 handoffs and confirm existing evidence, holds, journals, and recovery fences survive activation and rollback.

## 5. Integrated verification and review

- [x] 5.1 Run focused tests and a clean Gradle build with real PostgreSQL and a separate simulator JVM over HTTP. Include applicable prior Payment, Ledger, and Modulith regressions. Map all 44 acceptance scenarios to observed results and run strict OpenSpec validation.
- [x] 5.2 Compare the changed architecture prose and diagrams with the final code, permissions, migration, and tests. Render affected Mermaid diagrams and verify local links and anchors. Record acceptance evidence, architecture review, limitations, and severity-tagged review findings with source references. Update [phase progress](../../../../docs/implementation-progress.md) and create the walkthrough, exercises, and unanswered knowledge check while keeping learner evidence pending.

## Implementation review

| Check | Evidence |
| --- | --- |
| Acceptance | [44 scenarios](../../../../docs/phases/6.1.md#acceptance-evidence) verified through PostgreSQL 17.12, separate simulator JVMs over HTTP, and controlled fault fixtures. |
| Focused Gradle | Reconciliation, payment recovery, Modulith, and Detekt passed with 52 tests. |
| Full Gradle | `./gradlew clean build` passed 325 tests. Both runs reported zero failures, errors, and skips. The clean build applied V19 and checked jOOQ, ktlint, Detekt, and JAR assembly. |
| Documentation | Headless Chrome rendered all 14 Mermaid diagrams. Verified local links and matched all 44 evidence rows to the spec. Compared [architecture](../../../../docs/architecture.md) and [workflows](../../../../docs/architecture-workflows.md#payment-reconciliation) against the exporter, schema, grants, worker handoff, and failure tests. |
| OpenSpec | Strict validation passed for the active change and 11 canonical specs. |

### Review findings

- **Low · accepted limitation.** Losing the original simulator can interrupt an unfinished capture. A coverage gap remains visible, and the stored capture prefix is retained. Completed captures can replay from PostgreSQL. [Runbook](../../../../docs/phases/6.1.md#operation-and-cutover)
- **Low · operational limitation.** The V17 upgrade and roles were exercised in isolated test databases. Production rollout still requires separate credentials and grants. [ADR 0021](../../../../docs/adr/0021-payment-reconciliation.md)
- Reviewed Kotlin boundaries, simulator authentication, PostgreSQL roles, evidence ordering, checkpoint rollback, case revisions, original-pin controls, and independent balance checks. No unresolved defects were found by the recorded verification.

## Workflow follow-up

- Present implementation acceptance evidence and architecture review for explicit approval before syncing the canonical spec or archiving the change.

## Archive review

- Human archive approval received on 2026-12-04. All 15 implementation tasks and all planning artifacts were complete.
- The [acceptance evidence](../../../../docs/phases/6.1.md#acceptance-evidence) maps RC-01 through RC-44 to 25 reconciliation tests in the pre-archive rerun. It passed 52 tests including the Payment recovery regressions and Modulith checks, with zero failures, errors, or skips. It used PostgreSQL 17.12 and separate authenticated simulator JVMs over HTTP for provider scenarios. Detekt passed. The implementation clean build passed 325 tests.
- Compared [module ownership and database relationships](../../../../docs/architecture.md), the [reconciliation workflow](../../../../docs/architecture-workflows.md#payment-reconciliation), and the [handoff](../../../../docs/architecture-workflows.md#payment-outcome-recovery) with the [simulator export](../../../../src/main/kotlin/com/finops/payment/internal/provider/SimulatorExports.kt), [V18 captures and findings](../../../../src/main/resources/db/migration/V18__payment_reconciliation.sql), [V19 operator commands](../../../../src/main/resources/db/migration/V19__reconciliation_operator.sql), and the [role grants](../../../../scripts/grant-payment-reconciliation.sql). All 14 Mermaid diagrams rendered, local links resolved, and the upgrade fixture preserved financial history.
- The [canonical payment reconciliation spec](../../../specs/payment-reconciliation/spec.md) preserves all nine requirements and 44 scenarios. [ADR 0021](../../../../docs/adr/0021-payment-reconciliation.md) retains the accepted decisions. Learner evidence is pending.
