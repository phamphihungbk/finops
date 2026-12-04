# ADR 0021 — Payment reconciliation

Accepted following explicit Phase 6.1 design approval. Archive approval was received on 2026-12-04. See the [OpenSpec design](../../openspec/changes/archive/2026-12-04-phase-6-1-reconciliation/design.md).

## Evidence and coverage

Export original simulator executions under an export-only credential. Snapshots freeze original instance identity, first-execution windows, and captured revisions. FinOps persists each verified page with its checkpoint, then freezes internal Payment facts and saves any same-snapshot cross-window key results. Match by instance and provider request ID. Stable source identity and UTC half-open windows keep boundary matches reproducible. A missing provider counterpart requires complete key coverage and dispatch ending before capture. Unverifiable coverage stays visible as a gap.

Replay uses both saved inputs. Use fresh captures to evaluate late data, with each source's capture order determining whether the new evidence can update an existing finding. Retain capture history, transitions, and operator decisions. [V18](../../src/main/resources/db/migration/V18__payment_reconciliation.sql)

## Operator authority

Inspection, run or replay execution, disposition, and requeue have separate PostgreSQL permissions. Mutating operator commands use duplicate-first UUID semantics, an expected case revision, and audit attribution from the login. Requeue affects one eligible handoff, retains prior attempt history, and starts a fresh bounded cycle. A separately privileged verifier attests the live original pin when needed. A matching live observation can explain a conflict only when it also matches the committed evidence under the Payment guard.

Export results stay investigative. Payment and Ledger retain existing claims, evidence validation, hold, and journal authority. [V19](../../src/main/resources/db/migration/V19__reconciliation_operator.sql) · [Event recovery ADR](0015-event-failure-recovery.md) · [Provider ADR](0018-simulated-provider-integration.md) · [Settlement ADR](0019-payment-settlement-and-reversals.md) · [Payment recovery ADR](0020-payment-outcome-recovery.md)
