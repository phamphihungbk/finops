# Living architecture documentation

**Status** — Implementation approved on 2026-12-03. Archive approved on 2026-12-03.

## Why

The [architecture overview](../../../../docs/architecture.md) mixes current and planned capabilities and lacks a reversal section. An independent documentation change can reconcile it with the implemented Phase 4.1 baseline and make that reconciliation a normal part of future OpenSpec work.

## What Changes

- Correct affected sections of the existing overview and add Mermaid views of the system, module dependencies, and PostgreSQL relationships.
- Add a single companion page for funding, transfer creation and replay, reversal, and outbox workflows. Link to it from the overview.
- Require every future change to assess documentation impact, update affected sections and diagrams where applicable, and record a reason when no update is needed. Verify the resulting documentation against the final implementation before archive.
- Preserve the roadmap and its phase status. This work has its own change history and review gate.

## Architecture documentation impact

The architecture overview needs corrected runtime and module boundaries, a reversal subsection, and system, module, and database diagrams. The new workflow companion needs funding, transfer creation and replay, reversal, and outbox views. The [design](design.md#use-seven-source-backed-mermaid-views) identifies the implementation sources for each view. The policy edits document when future changes capture and verify this impact.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

None. This change documents the existing system and revises review practice. Its metadata declares `skip_specs: true`.

## Impact

| Path | Proposed change |
| --- | --- |
| [docs/architecture.md](../../../../docs/architecture.md) | Extend the existing sections in place with corrected descriptions, three overview diagrams, a reversal section, and links to the workflows. |
| `docs/architecture-workflows.md` | Create one companion page for the four workflow diagrams, with references to source, migrations, tests, and accepted decisions. |
| [AGENTS.md](../../../../AGENTS.md) | Cover explicitly requested independent changes and establish the architecture documentation obligation. |
| [openspec/config.yaml](../../../config.yaml) | Add architecture impact prompts and verification guidance to the existing artifact and operation rules. |
| [docs/openspec-workflow.md](../../../../docs/openspec-workflow.md) | Explain where to record impact, verification evidence, and reasons for leaving documentation untouched. |

The preservation scope includes the roadmap, phase specifications and progress, requirements, financial invariants, accepted ADRs, archived changes, canonical specs, existing learning diagrams, application and test code, migrations, runtime scripts, and CI. The approved plan includes no moves, renames, or replacements. Implementation requires explicit design approval.
