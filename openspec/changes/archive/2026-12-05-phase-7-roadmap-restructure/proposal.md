# Phase 7 roadmap restructure

## Why

Move optional Kubernetes deployment and developer workflows ahead of production engineering so observability, security, performance, and distributed reliability can use a common multi-instance environment. Phase 6.3 is complete and archived. [Roadmap](../../../../docs/roadmap.md) · [Implementation progress](../../../../docs/implementation-progress.md)

## What Changes

- Define five sequential review units from Kubernetes and developer experience through distributed final verification.
- Move the initial image, probes, and graceful shutdown setup to 7.1. Move Observability and Security Hardening to 7.2 and 7.3. Consolidate JVM and PostgreSQL performance in 7.4 and retain integrated lifecycle and packaging verification in 7.5.
- Permit optional local Kubernetes deployment and verification within project scope. Record the proposed deployment and Makefile as future 7.1 work alongside the existing Gradle and Compose workflow.

## Capabilities

This is a documentation-only change with no new or modified runtime capabilities. Current canonical specifications continue to describe the implemented system.

## Impact

Update the roadmap, the six Phase 7 planning documents, the Kubernetes scope sentence in the requirements, and the pending Phase 7 progress entries. Keep numbered paths stable. The user approved this scope before changes. A separate Phase 7.1 OpenSpec design and approval will govern deployment implementation. [Approval gates](../../../../AGENTS.md#openspec-approval-gates)

## Architecture documentation impact

The implemented system context, modules, database relationships, and business workflows still match the completed application. The roadmap adds deployment intent only, so no change to the implemented architecture prose or Mermaid diagrams is needed. Phase 7.1 must update the deployment context and relevant diagrams against the actual image, chart, roles, probes, and rollout evidence. [Current architecture](../../../../docs/architecture.md) · [Architecture documentation review](../../../../docs/openspec-workflow.md#architecture-documentation-review)
