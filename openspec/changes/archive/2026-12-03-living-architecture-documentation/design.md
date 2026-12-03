# Living architecture documentation design

**Status** — Implementation approved on 2026-12-03. Archive approved on 2026-12-03.

## Context

The [overview](../../../../docs/architecture.md) remains the architectural entry point. Its phase sections preserve useful detail, while the top-level module and write-path summaries mix implemented and planned behavior. Phase 4.1 adds committed outbox recording and guarded claim operations. Production polling and Kafka belong to later phases. The existing learning guides already use Mermaid for phase-specific teaching.

## Goals / Non-Goals

**Goals**

- Describe the current system through Phase 4.1 with diagrams traceable to repository evidence.
- Keep overview and workflow documentation navigable and scoped to the affected parts of the system.
- Make the architecture impact decision and verification evidence visible during each OpenSpec change.

**Non-goals**

Changes to application behavior, financial policy, authorization, table definitions, the roadmap, phase records, existing ADRs, or canonical capability specs. New CI, documentation tooling in the repository, and automatic diagram generation are outside this scope.

## Decisions

### Extend the existing architecture overview

Keep the existing sections and their anchors. In the top-level narrative, distinguish implemented boundaries from planned directions, correct the Outbox dependencies, and qualify transfer HTTP activation. Add a reversal subsection between idempotency and the outbox. Cite existing ADRs for policy and summarize only the architectural consequences. Link to the workflow page from the overview. A single overview with every sequence inlined would increase navigation cost, so put the detailed workflow diagrams together on one companion page.

### Use seven source-backed Mermaid views

| View | Location | Evidence to verify |
| --- | --- | --- |
| System context | Architecture overview | [Spring configuration](../../../../src/main/resources/application.yml) and [security wiring](../../../../src/main/kotlin/com/finops/config/ApiSecurity.kt). Show API clients, the configured JWT issuer, one Spring Boot deployment, and PostgreSQL. Identify profile-dependent gates in captions. |
| Module dependencies | Architecture overview | [Module assertions](../../../../src/test/kotlin/com/finops/ArchitectureTest.kt) and imports in the business packages. Arrows point from caller to dependency. Depict Account, Ledger, Shared, Transfer, and Outbox, with framework wiring distinguished from business calls. |
| Database relationships | Architecture overview | [Flyway migrations V1–V8](../../../../src/main/resources/db/migration). Distinguish declared foreign keys from other commit-time checks. Show the ledger account projection, transfer participants, journal linkage, optional reversal, and reciprocal outbox linkage. Annotate historical transfers without event IDs and new transfers with exactly one matching event. |
| Synthetic funding | Workflow companion | [LedgerService](../../../../src/main/kotlin/com/finops/ledger/LedgerService.kt) and [ledger posting ADR](../../../../docs/adr/0007-ledger-accounting-and-posting.md). Trace the Account lock, journal claim, liability provisioning, seal, and projection update through the commit. |
| Transfer creation and replay | Workflow companion | [TransferService](../../../../src/main/kotlin/com/finops/transfer/TransferService.kt), [retry implementation](../../../../src/main/kotlin/com/finops/transfer/internal/TransferTransaction.kt), and [idempotency ADR](../../../../docs/adr/0011-transfer-idempotent-replay.md). Distinguish replay or rejection from a new write. Show exact journal posting and event recording in one commit, with the retry loop outside the transaction and after confirmed rollback. |
| Reversal | Workflow companion | [TransferReversalService](../../../../src/main/kotlin/com/finops/transfer/internal/TransferReversalService.kt) and the [reversal ADR](../../../../docs/adr/0012-transfer-reversals.md). Show the admin boundary, replay and eligibility branches, inverse journal, and immutable original linkage. |
| Outbox claim lifecycle | Workflow companion | [V8](../../../../src/main/resources/db/migration/V8__transactional_outbox.sql), [worker](../../../../src/main/kotlin/com/finops/outbox/internal/OutboxWorker.kt), and the [canonical outbox spec](../../../specs/transactional-outbox/spec.md). Trace separate claim and acknowledgment commits, expiry and reclaim with a fresh token, and rejection of stale or expired acknowledgments. Identify the Phase 4.1 worker as a test path. |

Use concise captions to state scope and link to source. Keep relationship cardinality, ownership, and transaction boundaries explicit. References to future behavior belong in labeled prose outside the current-state diagrams.

### Record impact during planning, verify it before archive

| Where | Rule |
| --- | --- |
| `AGENTS.md` | Establish the standing obligation for all future changes. Scope a change to the requested phase or independently approved work. Require an impact assessment even for changes that leave architecture documentation unaffected. |
| OpenSpec proposal rules | Add an architecture documentation impact entry. Record affected documents, sections, and diagram identifiers with their evidence sources. A no-impact decision includes a specific reason. Allow an independent change to identify its approved scope instead of a roadmap slice. |
| OpenSpec task rules and apply guidance | Require explicit documentation and diagram tasks for affected architecture or business workflows. Update only those sections and diagrams. Recheck the provisional impact assessment against the final implementation and record changes to it. Keep phase progress, ADR, and learning evidence requirements where applicable. |
| OpenSpec archive guidance and workflow guide | Verify changed documentation and diagrams against final code, configuration, migrations, and tests. Record links, diagram rendering results, and any verification limitation in the change. Review the no-impact reason when applicable. Retain the existing human approval rules. |

Author and reviewer perform the checks as part of normal OpenSpec work. CLI rules and guidance make the decision visible. A human assesses factual accuracy and the sufficiency of a no-impact reason.

## Risks / Trade-offs

- Diagrams can duplicate authoritative contracts. Keep them focused on boundaries and flows, with short references instead of copying invariants or API fields.
- A companion page creates one extra navigation step. Use direct links from the overview and retain existing learning diagrams in place.
- Rendered Mermaid syntax establishes legibility. Validate the depicted states, dependencies, and cardinalities separately against repository evidence.

## Verification

Trace each view to its evidence and record the result. Render all seven new Mermaid blocks with a compatible renderer and record the renderer/version and result. Resolve local links and changed anchors. Confirm that proposal, task, apply, and archive instruction outputs surface the intended guidance. Review impact examples for one architecture-affecting change and one unaffected change. Run strict OpenSpec validation and inspect the resulting file list for scope. Keep evidence in this independent change. Existing ADRs are references for the review.
