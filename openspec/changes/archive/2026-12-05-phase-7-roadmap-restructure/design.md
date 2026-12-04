# Phase 7 roadmap design

## Context

The current Compose path starts PostgreSQL and runs the Spring Boot application through Gradle. Phase 6.3 verified the existing outbox, Kafka groups, and consumer isolation. The Kubernetes deployment plan preserves one modular monolith and the PostgreSQL transaction boundary. [README](../../../../README.md) · [Modular monolith ADR](../../../../docs/adr/0001-modular-monolith.md) · [Transaction ADR](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md)

## Goals and boundaries

Record the approved sequence, scope, prerequisites, and acceptance criteria in the Phase 7 roadmap. Keep completed roadmap phases, accepted ADRs, financial invariants, canonical specs, and archives as historical and behavioral evidence. The deployment design and all runtime changes belong to separate Phase 7 changes.

## Decisions

- Keep the numeric phase filenames. Map former 7.1 Observability to 7.2 and former 7.2 Security review to 7.3 Security Hardening. Combine former 7.3 JVM performance and former 7.4 Database performance into 7.4. Expand 7.5 with explicit distributed verification.
- Record Kind, one FinOps image and Deployment, a local PostgreSQL and Kafka baseline, separate migration and runtime credentials, explicit Kubernetes authentication, and opt-in CPU autoscaling as proposed 7.1 design choices. Review those choices separately before implementing them.
- Describe the planned Makefile as a thin command layer over Gradle, Docker Compose, Docker, Kind, Helm, and kubectl. Document runnable commands in the README during 7.1 after confirming their behavior.
- Keep PostgreSQL, Kafka, provider pinning, and recovery guarantees authoritative through their existing specifications. Treat their multi-instance behavior as verification work. [Financial invariants](../../../../docs/financial-invariants.md) · [Payment recovery](../../../specs/payment-recovery/spec.md) · [Kafka delivery](../../../specs/transfer-event-delivery/spec.md)
- Confirm the final diff contains only the planning record and approved roadmap docs. Verify local links, sub-phase dependencies, and strict OpenSpec validation. Phase 7 implementation and learning stay pending.

## Risks and trade-offs

Numeric paths stay stable while their future phase titles change. Chapter-level link text and dependency chains must move together. Kind provides a repeatable application-replica environment with local, single-instance dependencies. Its evidence cannot establish infrastructure high availability. Kubernetes-specific architecture diagrams can be verified once the deployment exists.
