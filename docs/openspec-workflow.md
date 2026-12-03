# OpenSpec workflow

FinOps uses OpenSpec for new changes starting with Phase 3.5. Existing phase specs and ADRs remain available as historical and roadmap references. Introduce main specs only as reviewed changes establish a behavior contract. The first pilot covers PostgreSQL concurrency.

## Start in Codex

The verified CLI version is 2.2.0. Project skills are generated for Codex under `.agents/skills/` with the core profile. A fresh checkout contains these skills. When deliberately regenerating after an upgrade, review the output before committing it.

```sh
openspec --version
openspec doctor
openspec init --tools codex --scope project --profile core
```

In Codex, invoke `$openspec-explore` or `$openspec-propose`. Codex Desktop can select the generated skill from the Skills picker. The CLI can also create a change and show the instructions for its planning artifacts.

```sh
openspec list
openspec list --specs
openspec new change <change-id>
openspec status --change <change-id>
openspec instructions proposal --change <change-id>
openspec validate <change-id> --strict
```

## Plan, approve, implement, verify, archive

1. **Explore.** Read the applicable phase or approved independent scope, required project documents, code, tests, and existing capability specs. Identify concrete evidence and discrepancies.
2. **Propose, specify, design, and plan tasks.** Describe the scope and affected invariants. Record the architecture documentation assessment. Write delta specs when behavior changes. Document the transaction and failure design, alternatives, limitations, and learning preview. Map implementation and verification tasks to the scenarios.
3. **Approve.** Follow the [approval gates](../AGENTS.md#openspec-approval-gates). A complete plan or valid delta only records planning state. The human approves the named design before Codex may apply it. Send material changes back for review.
4. **Implement and verify.** Invoke `$openspec-apply-change` after approval. Keep the approved scope. Validate the delta and run the applicable build and tests, including deterministic PostgreSQL concurrency and rollback checks for financial changes. Compare stored projections with an independent aggregate when relevant. Record actual outcomes, blockers, and limitations in the change and in [phase progress](implementation-progress.md) where applicable. Keep [learning documentation](learning/workflow.md) independent of test results.
5. **Review and archive.** Verify the architecture documentation assessment and its evidence. For significant changes, present the change, evidence, and ADR alignment and wait for explicit human approval before spec sync or archive. Use `$openspec-archive-change` in Codex or `openspec archive <change-id>` to apply the verified delta and store the change under `openspec/changes/archive/`. Update any active-change links to the archive and check `openspec validate --all --strict` and `openspec validate --archived --strict`.

## Architecture documentation review

1. **Proposal.** Add an **Architecture documentation impact** section to every change. Cite implementation sources and identify the affected document, section, and diagram. If the change has no documentation impact, write a specific reason.
2. **Tasks and implementation.** For architecture or business workflow changes, add explicit tasks for the affected prose and diagrams. Update only those sections and preserve unrelated documentation. Recheck the proposal assessment against the final diff and record any change in scope.
3. **Review before archive.** Compare changed prose and diagrams with the final code, configuration, migrations, and tests. Render changed Mermaid blocks and check local links and anchors. Record the source references, checks and results, and any limits in the change. When no update is needed, verify that the recorded reason still holds. OpenSpec surfaces instructions for this review. A human assesses accuracy.

## Documentation ownership

| Location | Responsibility |
| --- | --- |
| [Agent instructions](../AGENTS.md) | Agent rules, approval gates, and verification duties. |
| [Requirements](requirements.md), [architecture](architecture.md), and [coding guidelines](coding-guidelines.md) | Project scope, topology, module ownership, and engineering conventions. |
| [Financial invariants](financial-invariants.md) and [ADRs](adr/) | Cross-cutting guarantees and accepted decisions with rationale. Link an ADR to the matching capability and update or supersede it in the same reviewed change when a decision changes. |
| [Roadmap](roadmap.md), [phase specs](phases/), and [progress](implementation-progress.md) | Milestone order, dependencies, phase scope, observed implementation evidence, and independent learning status. As phases migrate, their detailed behavior can be delegated to linked specs. |
| [Learning](learning/workflow.md) | Objectives, source code walkthroughs, Kotlin/JVM, Spring, database and financial behavior, hands-on exercises, and interview questions. |
| [OpenSpec configuration](../openspec/config.yaml) | Schema, brief project context, artifact rules, and apply/archive guidance. Build files govern dependency versions. |
| `openspec/specs/` | Current verified behavior for capabilities adopted so far. Use capability names that survive phase numbers. |
| `openspec/changes/` | Proposed deltas and their design and verification tasks. The archive retains reviewed historical deltas. |

Use the [Phase 3.5 pilot](phases/3.5.md) as the first migration slice. Use the relevant roadmap phase or the explicitly approved independent scope to seed a bounded change. Add or modify only the capability requirements touched by the change. Preserve older phase files and ADRs. A migrated phase can replace overlapping detail with links during a reviewed documentation edit. The OpenSpec CLI checks artifacts but cannot enforce human approval or prove a financial invariant from prose.
