# Phase 6.2 tasks

Implementation starts after explicit human approval of the [design](design.md). Scenario IDs refer to the [risk assessment delta](specs/risk-assessment/spec.md).

## 1. Simulator and authenticated approvals

- [x] 1.1 Implement the separate authenticated deterministic risk simulator and versioned request and decision formats. Verify allow, deny, request authentication, strict input handling, and privacy of beneficiary details with a separate JVM over HTTP (RA-17, RA-18). Update the system context diagram from the actual network and credential boundaries.
- [x] 1.2 Implement JVM and PostgreSQL command encodings and restricted HMAC verification. Use shared golden vectors for both operations, exact amount and currency, Unicode, identity terms, and envelope fields. Verify altered terms, tampering, malformed or unsupported approvals, and exact expiry in real PostgreSQL (RA-19 through RA-21). Document the verified wire and expiry contract in the runbook.
- [x] 1.3 Add guarded key provisioning, overlapping rotation, and revocation. Test both valid keys, retired and unknown keys, revocation racing admission, and actual denied runtime and policy-admin access using independent PostgreSQL sessions. Inspect routine diagnostics for protected material (RA-22 through RA-25). Document roles and rotation from the final grants.

## 2. Shared policy, UTC usage, and integrity

- [x] 2.1 Add immutable policy versions, guarded audited cap updates, and exact minor-unit cap checks. Verify equality, excess, overflow prevention, missing settings, authenticated actor, racing updates, and privilege denial using PostgreSQL (RA-04 through RA-06, RA-40 through RA-42). Document policy activation and cap changes.
- [x] 2.2 Implement immutable per-operation charges and shared customer-and-currency budget serialization. Verify cross-account scope, customer and currency isolation, concurrent first use and increments, and both midnight cases against a controlled clock and independent sessions. Reconstruct totals from charges (RA-03, RA-12 through RA-15). Update the PostgreSQL relationships diagram from the implemented constraints.
- [x] 2.3 Enforce matching verified charges under PostgreSQL commit guards and restricted runtime privileges. Under the actual grants, exercise missing or changed authority, duplicate operation and decision identities, forbidden direct counter or charge writes, and rollback of financial effects and usage (RA-07, RA-37 through RA-39). Document the SQL boundary and update the financial invariants.

## 3. Transfer and reservation admission

- [x] 3.1 Integrate risks into the new-transfer path, preserving authorized replay, ownership, collisions, Ledger seal, and outbox commit. Verify real posting and replay, eligibility and funds rejection, and provider denial and unavailable responses. Gate a duplicate on real HTTP to verify a concurrent committed result wins (RA-01, RA-08, RA-26 through RA-31). Update the transfer workflow diagram.
- [x] 3.2 Integrate new reservation admission with the guarded Payment and Ledger transaction. Verify available funds and version handling, exact duplicate reservation, cancellation and confirmed rejection, reversal on a later day, and no new charge from submission, settlement, or recovery. Compare held and booked funds independently (RA-02, RA-08 through RA-11, RA-26 through RA-31). Update the reservation workflow diagram.
- [x] 3.3 Verify the cross-path lock order with barriers and independent PostgreSQL sessions. Race transfer and reservation against the same budget, and confirm the HTTP wait leaves Account, Ledger balance, and Payment rows independently accessible. Verify the last budget lock introduces no new financial lock acquisition (RA-14 through RA-16, RA-31). Update the shared admission workflow and module diagrams from the observed paths.

## 4. Retry and activation

- [x] 4.1 Extend the existing outer retry boundaries to three total attempts with expiry accounting. Verify real deadlock and serialization rollback, unexpired reuse, midnight resampling, lock-wait expiry, refreshed denial or outage, and exhaustion. Check rollback and JDBC cleanup before any refresh and check exact replay after an uncertain commit (RA-32 through RA-36). Include the retry sequence in the admission workflow.
- [x] 4.2 Implement the durable activation and authorization-pause controls. Verify an isolated pre-cutover upgrade with existing transfers and holds, zero historical charges, first-day enforcement, an old-writer or flag bypass attempt, and operational rollback preserving replay and Payment recovery (RA-43 through RA-46). Document the UTC cutover and recovery-forward procedure.
- [x] 4.3 Record the approved design in a new ADR and link the existing transaction, concurrency, replay, reservations, and settlement ADRs. Verify the runbook against the implemented roles, runtime settings, activation gates, and separate simulator process.

## 5. Integrated verification and review

- [x] 5.1 Run focused tests and a clean Gradle build using real PostgreSQL and a separate simulator JVM over HTTP. Include current transfer, Ledger, Payment, outbox, recovery, and Modulith regressions. Map all 46 acceptance scenarios to observed results and run strict OpenSpec validation.
- [x] 5.2 Compare the affected architecture prose and diagrams with the final code, migrations, grants, and tests. Render affected diagrams and verify local links and anchors. Record evidence, architecture review, limitations, and severity-tagged review findings with source references. Update [phase progress](../../../../docs/implementation-progress.md) and add a walkthrough, exercises, and unanswered knowledge check while keeping learner evidence pending.

## Implementation review

Human design approval received on 2026-12-04.

| Check | Evidence |
| --- | --- |
| Acceptance | [46 scenarios](../../../../docs/phases/6.2.md#acceptance-evidence) verified with PostgreSQL 17.12 Testcontainers and a separate simulator JVM over HTTP. Scenarios use passing test results and link to their assertions. |
| Full Gradle | `./gradlew build --continue` passed 360 tests with zero failures, errors, or skips after correcting the cross-currency fixture. The preceding clean run regenerated jOOQ with Flyway V20 and found the fixture assumed support for JPY customer accounts. Compilation, ktlint, Detekt, Modulith and JAR assembly passed. Regression suites included Kafka, Ledger, Transfer, Payment, recovery and reconciliation. |
| Packaged simulator | The application JAR launched the simulator main in a separate JVM. Its authenticated HTTP endpoint returned signed allow and deny decisions. An invalid bearer returned 401. |
| Architecture | Headless Chrome rendered all 15 Mermaid diagrams. Checked 412 local links. Compared [context and module ownership](../../../../docs/architecture.md), [transaction workflows](../../../../docs/architecture-workflows.md#shared-risk-admission), and the [runbook](../../../../docs/phases/6.2.md#operations-and-cutover) against the final code, migration, grants and tests. |
| OpenSpec | Explicit strict validation of this change and strict validation of the project passed. |

### Review findings

- **Low · accepted limitation.** Shared usage deliberately serializes a customer's authorizations within one currency across accounts. This trade-off applies even where the underlying Ledger writes would otherwise be independent. No performance benchmark was run. [Admission lock](../../../../src/main/resources/db/migration/V20__risk_assessment.sql)
- **Low · operational limitation.** The UTC cutover and recovery-forward pause were exercised in isolated test databases. Production activation requires the coordinated writer drain, separate roles and provisioned key material. [Operations and cutover](../../../../docs/phases/6.2.md#operations-and-cutover)
- Reviewed Kotlin boundaries, Spring transaction cleanup, exact PostgreSQL arithmetic, real deadlock and failure handling, authorization grants, audit attribution, and module dependencies. No unresolved defects were found by the recorded verification.

## Workflow follow-up

- Present implementation acceptance evidence and architecture review for explicit approval before syncing the canonical spec or archiving the change.


## Archive review

- Human archive approval received on 2026-12-04. All 14 implementation tasks and all four planning artifacts were complete.
- The [acceptance evidence](../../../../docs/phases/6.2.md#acceptance-evidence) maps RA-01 through RA-46 to 34 Risk Assessment tests in the pre-archive run. All 39 tests passed with zero failures, errors, or skips, including five Modulith checks. PostgreSQL 17.12 Testcontainers and separate risk simulator JVMs over HTTP exercised the admission contract. Detekt passed. The implementation full build passed 360 tests.
- Compared [system context, modules, and database relationships](../../../../docs/architecture.md) and [admission workflows](../../../../docs/architecture-workflows.md#shared-risk-admission) with the [application integration](../../../../src/main/kotlin/com/finops/risk/RiskAdmission.kt), [V20 guard](../../../../src/main/resources/db/migration/V20__risk_assessment.sql), [role grants](../../../../scripts/grant-risk-runtime.sql), and [retry tests](../../../../src/test/kotlin/com/finops/payment/RiskRetryTest.kt). Clarified the transfer and reservation diagram branches. All 15 Mermaid diagrams rendered and local links and anchors resolved.
- The [canonical Risk Assessment specification](../../../specs/risk-assessment/spec.md) preserves all nine requirements and 46 scenarios. [ADR 0022](../../../../docs/adr/0022-risk-assessment.md) retains the accepted decisions. Cutover and operational pause were verified in isolated test databases. Learner evidence is pending.
