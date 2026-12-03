# Living architecture documentation tasks

Implementation starts after explicit human approval of the [design](design.md). This is an independent documentation change. Keep scope and verification evidence here.

## 1. Architecture overview

- [x] 1.1 Reconcile the current module table, write paths, and route activation descriptions with source and configuration. Separate implemented capabilities from roadmap directions. Add the reversal subsection in place and verify that the existing overview heading anchors still resolve.
- [x] 1.2 Add the system context and module dependency Mermaid diagrams to the overview. Render both and compare their nodes, boundary labels, and arrows with Spring configuration, Kotlin imports, and the Modulith architecture test.
- [x] 1.3 Add the PostgreSQL relationships Mermaid diagram to the overview. Render it and verify ownership, keys, cardinalities, and historical versus new transfer linkage against V1–V8, including the distinction between foreign keys and deferred journal checks.

## 2. Workflow companion

- [x] 2.1 Create `docs/architecture-workflows.md` and link it from the overview. Add the synthetic funding and transfer creation/replay diagrams. Render both and trace the normal, replay, rejection, and confirmed-abort paths through the actual services and transaction tests.
- [x] 2.2 Add reversal and outbox claim lifecycle diagrams to the companion. Render both and verify admin eligibility, inverse journal linkage, separate worker commits, expiry-only reclaim, and fenced acknowledgment against the source, migrations, and integration tests. Identify production delivery as a future phase.

## 3. Maintenance guidance

- [x] 3.1 Update `AGENTS.md` and `docs/openspec-workflow.md` with the impact assessment and pre-archive verification process. Review an affected workflow example and a no-impact example. Verify that each explains where to record the decision, update scope, and evidence.
- [x] 3.2 Extend proposal rules, task rules, and apply/archive guidance in `openspec/config.yaml`. Inspect the generated OpenSpec instructions to confirm the prompts appear at the right stages. Preserve current financial verification and approval gates and make roadmap-specific expectations conditional for independent changes.

## 4. Review evidence

- [x] 4.1 Record the renderer and results for all seven diagrams, local link and anchor checks, source comparisons, and strict OpenSpec validation. Review the final file list against the proposal's preservation scope and present any verification limits for review.

## Verification evidence

### Architecture views

| View | Verified behavior and evidence |
| --- | --- |
| [System context](../../../../docs/architecture.md#system-context) | Compared the single deployment, PostgreSQL connection, issuer profiles, and separate activation flags with [Spring configuration](../../../../src/main/resources/application.yml) and [security wiring](../../../../src/main/kotlin/com/finops/config/ApiSecurity.kt). |
| [Module dependencies](../../../../docs/architecture.md#module-ownership-and-allowed-directions) | Compared package imports and [Modulith checks](../../../../src/test/kotlin/com/finops/ArchitectureTest.kt). The two tests passed with `./gradlew --no-daemon test --tests com.finops.ArchitectureTest` on Java 21. |
| [PostgreSQL relationships](../../../../docs/architecture.md#postgresql-relationships) | Compared cardinalities and commit-time conditions with [V3–V8](../../../../src/main/resources/db/migration). The overview preserves the distinct historical and new transfer rules for outbox events and identifies trigger-enforced journal checks separately from foreign keys. |
| [Synthetic funding](../../../../docs/architecture-workflows.md#synthetic-funding) | Traced authorization by the trusted service boundary, Account locking, reference claim, cash debit, customer credit, seal, and projection update through [LedgerService](../../../../src/main/kotlin/com/finops/ledger/LedgerService.kt) and the [funding regressions](../../../../src/test/kotlin/com/finops/ledger/internal/LedgerFundingIntegrationTest.kt). |
| [Transfer creation and replay](../../../../docs/architecture-workflows.md#transfer-creation-and-replay) | Traced replay and collision resolution, new transfer insertion, Ledger posting, and completion event append through [TransferService](../../../../src/main/kotlin/com/finops/transfer/TransferService.kt), [retry handling](../../../../src/main/kotlin/com/finops/transfer/internal/TransferTransaction.kt), and the [confirmed-abort regression](../../../../src/test/kotlin/com/finops/transfer/invariants/FinancialInvariantSchedulesTest.kt). |
| [Transfer reversal](../../../../docs/architecture-workflows.md#transfer-reversal) | Compared the admin gate, replay and eligibility branches, original linkage, and inverse postings with [TransferReversalService](../../../../src/main/kotlin/com/finops/transfer/internal/TransferReversalService.kt) and the [reversal tests](../../../../src/test/kotlin/com/finops/transfer/TransferReversalIntegrationTest.kt). |
| [Outbox claims](../../../../docs/architecture-workflows.md#outbox-claim-lifecycle) | Checked that claims and acknowledgments commit separately, expiry has no write, reclaim issues a fresh token, and late acknowledgment leaves the row unchanged. Checked the current test-worker boundary against [V8](../../../../src/main/resources/db/migration/V8__transactional_outbox.sql) and [worker tests](../../../../src/test/kotlin/com/finops/outbox/OutboxWorkerIntegrationTest.kt). |

Mermaid 11.12.0 rendered all seven blocks to nonempty SVG in headless Chrome 158.0.8127.107. The renderer and output were held in temporary storage. The diagrams were compared with repository evidence through Phase 4.1. Rendering and link checks were local.

### Maintenance and scope

- The CLI returned the new impact prompt in proposal instructions, documentation and diagram tasks in task instructions, and final-evidence guidance in apply and archive instructions. Reviewed the [workflow instructions](../../../../docs/openspec-workflow.md#architecture-documentation-review) against those outputs.
- **Affected example:** A change to the outbox acknowledgment transaction would name the outbox section and lifecycle diagram, link the SQL and worker tests, and track their updates and rendered verification.
- **No-update example:** An isolated spelling correction in a test name would record that it changes no module boundary, schema, transaction, or workflow shown in architecture documentation. The reviewer confirms that reason against the final diff.
- All existing architecture headings and anchors were preserved. Local links resolved. The diff matched the five approved documentation and policy paths and four planning files. `git diff --check` and `openspec validate --all --strict` passed. The CLI accepted the documentation-only change with its spec artifact skipped.

## Workflow follow-up

- Present the implemented documentation and verification evidence for explicit archive approval. After approval, archive the independent change and verify the archived result.

Archive review on 2026-12-03 rerendered all seven diagrams, reran both Modulith tests, and rechecked maintenance instructions, links, and approved file scope.
