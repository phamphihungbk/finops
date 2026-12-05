# ADR 0024 — Local Kind deployment and developer workflows

- Status: Accepted for Phase 7.1 by explicit design approval
- Date: 2026-12-05

## Context

FinOps needs a reproducible multi-replica environment for the remaining production engineering phases. The existing Compose, Gradle and Testcontainers workflow serves day-to-day development.

## Decision

Keep one Spring Boot deployment and build its executable JAR on the host. Package it in a pinned JVM runtime image. Use Make to delegate to Gradle, Compose, Kind, kubectl, and Helm. Put persistent PostgreSQL and authenticated Kafka in an independent Helm release. Keep Kubernetes Secrets scoped to the named Kind environment and use short-lived synthetic JWTs through localhost port forwarding. Use separate database and Kafka identities.

Run provisioning, Flyway, and grants before rolling the application. Bind approval for a schema change over a running release to its revision, image, and the target migration set. Roll back only to a compatible app revision and retain applied schema and infrastructure state. Use a separate startup budget and database-aware readiness. Budget four overlapping workloads for the opt-in two-to-three CPU autoscaler.

## Consequences

The local cluster exercises shared dependency outages and application replacement with the real storage and delivery stack. A single database and broker constrain availability. Synthetic keys and the Kind metrics transport settings are for disposable development clusters. The [deployment workflow](../architecture-workflows.md#kind-deployment) records the release gates. [Modular monolith](0001-modular-monolith.md) · [Foundation build](0004-foundation-build-and-schema-generation.md) · [Event recovery](0015-event-failure-recovery.md)
