# Roadmap

Complete each milestone in order. Sub-phases are independent review units. Parent specifications describe the integrated milestone. Use the [learning workflow](learning/workflow.md) at every requested step. The [progress log](implementation-progress.md) records implementation evidence and learner completion.

## [0 — Planning and engineering standards](phases/0.md)

## [1 — Kotlin and Spring Boot foundation](phases/1.md)

Entry depends on Phase 0.

## [2 — Account management](phases/2.md)

Entry depends on Phase 1.

## [3 — Ledger and internal transfers](phases/3.md)

Entry depends on Phase 2.

- [3.1 — Money and currency](phases/3.1.md)
- [3.2 — Double-entry ledger](phases/3.2.md)
- [3.3 — Balance management](phases/3.3.md)
- [3.4 — Internal transfers](phases/3.4.md)
- [3.5 — Database concurrency](phases/3.5.md)
- [3.6 — Transfer idempotency](phases/3.6.md)
- [3.7 — Transfer reversals](phases/3.7.md)
- [3.8 — Financial invariant verification](phases/3.8.md)

## [4 — Reliable event processing](phases/4.md)

Entry depends on Phase 3.

- [4.1 — Transactional outbox](phases/4.1.md)
- [4.2 — Kafka integration](phases/4.2.md)
- [4.3 — Event failure recovery](phases/4.3.md)

## [5 — External payments](phases/5.md)

Entry depends on Phase 4.

- [5.1 — Payment domain and state machine](phases/5.1.md)
- [5.2 — Balance reservations](phases/5.2.md)
- [5.3 — Simulated provider integration](phases/5.3.md)
- [5.4 — Settlement and payment reversals](phases/5.4.md)
- [5.5 — Ambiguous outcomes and recovery](phases/5.5.md)

## [6 — Reconciliation, risk, and notifications](phases/6.md)

Entry depends on Phase 5.

- [6.1 — Reconciliation](phases/6.1.md)
- [6.2 — Risk assessment](phases/6.2.md)
- [6.3 — Notifications](phases/6.3.md)

## [7 — Production readiness](phases/7.md)

Entry depends on Phase 6.

- [7.1 — Kubernetes Deployment and Developer Experience](phases/7.1.md)
- [7.2 — Observability](phases/7.2.md)
- [7.3 — Security Hardening](phases/7.3.md)
- [7.4 — Performance Engineering](phases/7.4.md)
- [7.5 — Distributed Reliability and Final Verification](phases/7.5.md)

Use [OpenSpec](openspec-workflow.md) for new changes starting with Phase 3.5. The [approval gates](../AGENTS.md#openspec-approval-gates) govern implementation and archive. Phase 1 requires explicit user approval. Resolve [open financial decisions](financial-invariants.md#open-decisions-and-deadlines) within their listed phases before coding affected behavior. Verify concurrent safeguards and idempotency before enabling money-moving transfer endpoints. Introduce Kafka when the outbox contract is ready.

Each milestone requires applicable checks, architectural and financial invariant verification, accurate documentation, and recorded limitations. Close learning work only after the learner demonstrates understanding. Schedule independent review after each major milestone and request each follow-on phase explicitly.
