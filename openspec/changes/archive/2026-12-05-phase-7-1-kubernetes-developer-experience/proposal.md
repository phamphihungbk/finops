# Phase 7.1 — Kubernetes Deployment and Developer Experience

## Why

FinOps needs a repeatable multi-instance environment for Phase 7 observability, security, performance, and distributed verification. Keep the existing Gradle and PostgreSQL Compose workflow available from the same developer entry point. [Phase 7.1](../../../../docs/phases/7.1.md) · [Current local workflow](../../../../README.md#run-locally)

## What Changes

- Add a root Makefile for prerequisite checks, local setup with a retained development signing key, Compose operations, Gradle checks, image packaging, and scoped Kind deployment and verification.
- Package the host-built Spring Boot executable JAR into one Java 21 runtime image. Deploy the modular monolith with two FinOps replicas behind a ClusterIP Service. Put PostgreSQL and authenticated Kafka in a separate Helm release with retained data and Kafka group state across FinOps reinstalls.
- Gate rollout on infrastructure provisioning and completion of the migration and grants Job. Require an explicit compatibility record before changing the schema over a live release. Restore the previous app revision after a failed compatible rollout.
- Provide Kind-only authentication, guarded secret and operator boundaries, Actuator probes, graceful rolling updates, and opt-in CPU autoscaling. Verify the deployment with an authenticated synthetic transfer, both existing Kafka consumer effects, and retained state.

## Capabilities

### New Capabilities

- `local-deployment` defines the developer workflows, local Kubernetes deployment, migration and compatibility gates, and observable acceptance checks.

### Modified Capabilities

The existing financial, delivery, and recovery contracts govern this deployment. The Kind workflow exercises them without changing their behavior. [Modular monolith ADR](../../../../docs/adr/0001-modular-monolith.md) · [Outbox spec](../../../specs/transactional-outbox/spec.md) · [Kafka delivery spec](../../../specs/transfer-event-delivery/spec.md) · [Notifications spec](../../../specs/notifications/spec.md)

## Impact

The implementation will affect image packaging, local workflow documentation, Helm and Kind configuration, configuration profiles, release tooling, and isolated verification fixtures. Existing Gradle CI remains the everyday verification path. The baseline uses the existing Ledger synthetic funding operation in an explicitly invoked Job. The baseline covers internal transfers and Kafka delivery. Payment and Risk simulators remain outside that baseline. Financial boundaries and accepted phase cutovers still apply. Implementation starts after explicit human approval. [Financial invariants](../../../../docs/financial-invariants.md) · [Approval gates](../../../../AGENTS.md#openspec-approval-gates)

## Architecture documentation impact

- Update [system context](../../../../docs/architecture.md#system-context) with Compose and Kind deployment views, separate releases, network and credential boundaries, and a deployment diagram. Use the Helm charts, Kind configuration, generated Secret references, and app settings as evidence.
- Add a release workflow to [architecture workflows](../../../../docs/architecture-workflows.md) covering broker bootstrap, the compatibility preflight, migration and grants, rollout, and conditional app rollback. Verify it against commands, Jobs, and fault tests.
- Update the [README](../../../../README.md), applicable [Kafka runbook](../../../../docs/kafka-runbook.md) sections, Phase 7.1 evidence, progress, learning material, and a new deployment ADR. Existing module ownership and financial diagrams continue to describe the same runtime boundaries. Render affected diagrams and validate links before archive. [Living architecture review](../../../../docs/openspec-workflow.md#architecture-documentation-review)
