# Phase 7.1 tasks

Implementation starts after explicit human approval of the [design](design.md). Scenario IDs refer to the [local deployment delta](specs/local-deployment/spec.md).

## 1. Developer workflows and image

- [x] 1.1 Add the thin root Makefile for prerequisite checks, setup, Compose, local application startup, and Gradle build, test, and quality checks. Verify the fresh-clone path, owner-only gitignored settings, stable key, missing prerequisite behavior, healthy local startup, data retention, and independence from Kubernetes tooling (KD-01 through KD-06). Document the verified local commands.
- [x] 1.2 Package the host-generated executable Gradle JAR with a Java 21 runtime image and load the specific image tag into Kind. Verify both a clean build with the existing PostgreSQL generation path and successful runtime image startup (KD-07). Record the image build and load commands.
- [x] 1.3 Add and verify named Kind and namespace scoping for Kubernetes targets, including wrong-context behavior and separate cluster deletion (KD-08, KD-09).

## 2. Infrastructure, credentials, and authentication

- [x] 2.1 Add the independent PostgreSQL and authenticated Kafka infrastructure release and first-use Kind Secrets. Verify fresh setup, reruns, reuse of credentials, and successful reinstall with retained PostgreSQL data, broker records, and consumer offsets (KD-10, KD-11, KD-15). Update the system context and deployment boundaries.
- [x] 2.2 Add the broker-admin Kafka bootstrap Job. Verify topic and ACL provisioning, authorized producer and consumer behavior, retention on repeated runs, and refusal on an existing partition-count mismatch (KD-12 through KD-14). Update the Kafka runbook.
- [x] 2.3 Add explicit Kind-only synthetic authentication, a shared Secret reference, and loopback port-forward access through the ClusterIP Service. Verify real authenticated traffic can reach both replicas and negative authentication and ownership requests produce no financial effects (KD-16, KD-17). Document profile and credential boundaries.

## 3. Migration and app rollout

- [x] 3.1 Add the release-scoped migration and grants Job using release migration inputs and a dedicated identity. Verify successful Job completion precedes app rollout, a failed or stale Job cannot authorize rollout, and restarting app pods use restricted credentials with Flyway disabled (KD-18, KD-21, KD-22).
- [x] 3.2 Gate schema changes over an existing release on an explicit record binding the running revision to the target schema. Verify a matching record, missing or mismatched records, and fail-before-migration behavior independently of Helm readiness (KD-19, KD-20). Draw the compatibility and migration workflow.
- [x] 3.3 Wait for app rollout and restore the preceding revision on failure only when compatible. Verify compatible rollback and the absence of an eligible revision, retaining applied migrations, grants, infrastructure, and data (KD-23, KD-24). Document the rollback and separate cutover procedure.

## 4. Health, rollout behavior, and capacity

- [x] 4.1 Wire separate Actuator startup, readiness, and liveness probes. Exercise initialization, PostgreSQL loss and recovery, and a Kafka outage with a committed transfer and retained event (KD-25 through KD-27).
- [x] 4.2 Configure two baseline replicas, CPU and memory requests and limits, graceful shutdown, and the agreed rollout parameters. Exercise continuous in-cluster Service traffic and deterministic interruption of event work, then verify durable recovery (KD-28, KD-29).
- [x] 4.3 Add the opt-in CPU HPA profile and connection-budget control. Observe scaling from two to three and back, and verify refusal when configured pools cannot fit four pods plus migration and operator headroom (KD-30, KD-31).

## 5. Acceptance and review

- [x] 5.1 Add an explicit short-lived Kind-only funding Job and `make k8s-verify`. Verify the existing Ledger funding path, a committed synthetic transfer and its two consumer effects, failure reporting, rollout, probes, scaling, and retained state. Run the existing Gradle CI checks separately from the Kind acceptance path (KD-32 through KD-35).
- [x] 5.2 Verify all 35 scenarios against the relevant real infrastructure and record actual commands, results, and limitations. Add the deployment ADR and update the README, Kafka runbook, phase evidence, progress, and learning record. Verify and render the affected deployment and release diagrams and check local links. Run strict OpenSpec validation and present the implementation for human review with learner evidence pending.

## Workflow follow-up

The user explicitly approved spec sync and archiving on 2026-12-05.


## Implementation review

The approved design is implemented. All 35 acceptance scenarios have observed evidence. The final `make k8s-verify` exited 0 with real Kind, PostgreSQL, and authenticated Kafka. The CI clean build passed 393 tests with zero failures, errors, or skips. Helm lint, strict OpenSpec validation, 17 Mermaid renders, and local documentation link checks passed. Learner evidence remains pending. [Phase evidence](../../../../docs/phases/7.1.md#acceptance-evidence)


## Archive review

### Acceptance

All 35 scenario IDs match their evidence rows. The pre-archive reruns passed the isolated Compose setup, startup and retention checks, the Kind acceptance command, and the migration compatibility and rollback fixtures. The Kind rerun served 105 ClusterIP requests with zero failures, scaled from two replicas to three and back, and preserved PostgreSQL effects, Kafka log ends and offsets, and credentials across app reinstall. The exact CI clean-build command ran 393 tests with zero failures, errors, or skips. Helm lint passed for both charts. [Scenario evidence](../../../../docs/phases/7.1.md#acceptance-evidence)

### Architecture documentation

The topology and deployment workflow were checked against the Helm charts, Kind launcher, application profile, migration and grants Job, Flyway history, and Kind test observations. The topology now shows loopback forwarding to a pod selected by the Service and the separate ClusterIP request path used for rolling verification. The workflow shows that broker bootstrap or capacity failure stops before migration. All 17 Mermaid diagrams rendered, and local paths and anchors passed before and after the move. The PostgreSQL and Kafka services each have one instance in this Kind environment. The four-pod connection budget covers the approved rollout profile, with prolonged termination overlap documented separately. [Topology](../../../../docs/architecture.md#phase-71-local-deployment) · [Deployment workflow](../../../../docs/architecture-workflows.md#kind-deployment) · [Charts](../../../../deploy/charts) · [Kind launcher](../../../../scripts/kind-dev.sh) · [Kind profile](../../../../src/main/resources/application-kind.yml) · [Migration Job](../../../../deploy/jobs/migrate.yaml) · [Deployment ADR](../../../../docs/adr/0024-local-kind-deployment.md)

### Specification

The canonical spec preserves the delta's purpose, nine requirements, and all 35 scenarios. [Local deployment spec](../../../specs/local-deployment/spec.md)
