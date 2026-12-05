# Phase 7.1 design — Kubernetes Deployment and Developer Experience

## Context

The Gradle wrapper builds and verifies the FinOps application on Java 21. jOOQ generation applies the real migrations to disposable PostgreSQL through Testcontainers. Compose runs local PostgreSQL on loopback. The local Spring profile binds HTTP to loopback and uses synthetic JWTs. Other environments use an explicit JWT issuer and audience. The existing Kafka runbook defines publisher and consumer identities, topic provisioning, PostgreSQL roles, and recovery. [Gradle build](../../../../build.gradle.kts) · [Compose](../../../../compose.yml) · [Spring settings](../../../../src/main/resources/application.yml) · [Local profile](../../../../src/main/resources/application-local.yml) · [Kafka runbook](../../../../docs/kafka-runbook.md)

## Goals and boundaries

Provide two reproducible development paths and a representative multi-pod verification environment for the existing monolith. Preserve PostgreSQL transaction ownership, authoritative journal and projections, exact money, transfer replay identities, outbox commit, and independent Kafka consumer effects. Startup, retries, and shutdown continue to use existing guarded recovery. The Kind baseline verifies application replicas on single-instance PostgreSQL and Kafka. Production infrastructure high availability, deployment to shared clusters, Phase 7.2 telemetry work, and Payment and Risk simulator acceptance belong to separate work. [Application architecture ADR](../../../../docs/adr/0001-modular-monolith.md) · [Transactions and delivery ADR](../../../../docs/adr/0003-transaction-and-delivery-boundaries.md)

## Decisions

### Host build and everyday workflow

The Makefile wraps existing tools. `doctor` checks Java 21, the Docker engine, and Compose. `setup` uses that check and creates a gitignored owner-only environment file on first use. Preserve existing settings and the signing key on reruns. `dev` sources the file, waits for Compose PostgreSQL, and invokes the existing Gradle `bootRun` local path. Document loading the same key in a second shell for token generation. `infra-down` delegates to ordinary Compose shutdown and preserves its data.

`build`, `test`, and `check` use the Gradle wrapper. `image-build` runs host `bootJar` through the same jOOQ generation path, then packages the executable JAR into a pinned Java 21 runtime image. Use an explicit image tag rather than `latest` and load that tag into Kind. The image build consumes the JAR without a Docker socket mount. Keep the existing Gradle CI workflow. [Gradle CI](../../../../.github/workflows/verify.yml) · [Build ADR](../../../../docs/adr/0004-foundation-build-and-schema-generation.md) · [Kind image loading](https://kind.sigs.k8s.io/docs/user/quick-start/#loading-an-image-into-your-cluster)

### Kind deployment, credentials, and infrastructure

Use a named Kind cluster and a dedicated namespace. Pass the derived and verified context and namespace explicitly to Kubernetes and Helm commands. Keep Kind prerequisite checks on Kubernetes targets. `k8s-up` composes cluster setup, infrastructure setup and bootstrap, application image build and load, and app deploy. `status`, `logs`, and `port-forward` use the same scope. `undeploy` removes only the FinOps release. The cluster deletion target explicitly deletes the named cluster and its cluster-local resources.

Use two Helm releases. The infrastructure release supplies PostgreSQL and authenticated Kafka, with development storage and Services. The FinOps release supplies the single monolith Deployment and ClusterIP Service. App uninstall and reinstall preserve data, topic logs, group offsets, and credentials. Use ConfigMaps for non-secret settings and named Kubernetes Secret references for credentials. Create Kind-only Secret values on first setup and reuse them. Keep Secrets outside the FinOps release uninstall lifecycle. Use separate database migration, runtime, consumer, and operator identities as required by the existing grants. Preserve separate Kafka principals and groups.

A separate infrastructure-owned Kafka bootstrap Job waits for broker availability, then uses broker-admin credentials to provision and verify the configured topic and the existing publisher and consumer ACL boundaries. Require its success before app rollout. Bootstrap reconciles the declared configuration while preserving records and offsets. A partition-count mismatch fails before any topic replacement or resize. [Kafka runbook](../../../../docs/kafka-runbook.md)

### App authentication, probes, and deployment gates

Use an explicit Kind-only profile with short-lived synthetic JWTs. Mount or reference the shared signing key from a Secret for both replicas. Keep normal ownership and scope enforcement. Bind to the pod interface for the ClusterIP Service and make localhost port-forwarding the developer path. Keep trusted issuer configuration for other environments.

Give startup its own probe budget. Readiness uses application readiness and PostgreSQL connectivity. Liveness checks process health independently of the broker and database. A Kafka outage leaves the app ready and live and retains committed outbox events for recovery. Use the existing Actuator health groups and verify their actual behavior under dependency faults. [Spring health settings](../../../../src/main/resources/application.yml) · [Kubernetes probe semantics](https://kubernetes.io/docs/concepts/workloads/pods/probes/)

Before a deployment that changes the schema over an existing release, check a compatibility record that identifies the running app revision and the exact target migration set. A matching record must establish that the previous revision can continue serving and can be restored against the target schema. Stop before migration if the record is missing or mismatched. Use a separately approved cutover for incompatible changes. Compose keeps its current startup migration behavior.

After preflight, `make deploy` runs a release-scoped migration and grants Job using release migration inputs and the existing role grant definitions. Use a dedicated migration identity. Keep rollout blocked until both migration and grants succeed. Job results are scoped to the requested release attempt so a stale success cannot authorize another rollout. FinOps app pods use the runtime credentials with Flyway disabled in Kubernetes. A failed Job leaves the running app revision serving. Diagnose a partial database change independently of app rollback.

Wait for app readiness after the Job. If rollout fails, restore a previous app revision only when it is compatible with the applied schema. When schema stays unchanged, use the preceding compatible app revision. Preserve migrations, grants, the infrastructure release, and retained data. Report a failed first install or an unavailable compatible revision without restoring an incompatible app. Existing coordinated cutover requirements still apply. [Risk cutover contract](../../../specs/risk-assessment/spec.md#requirement-phase-activation-is-coordinated-and-durable)

### Rolling operation and capacity

Run two replicas behind the ClusterIP Service with `maxUnavailable: 0` and `maxSurge: 1`. Set CPU and memory requests and limits. Bound termination with sufficient time for the configured HTTP and worker shutdown phases. Use lease expiry, Kafka redelivery, and existing guarded recovery for unfinished work. Send continuous traffic through the ClusterIP Service from inside Kind so rollout verification observes Kubernetes service routing.

Use an opt-in CPU HPA profile with metrics available and bounds of two to three replicas. The PostgreSQL capacity check covers four pods during rollout, summing every enabled pool per pod plus migration and operator headroom. Verify autoscaling with controlled load and exercise scale-in after load drops. [Kubernetes HPA](https://kubernetes.io/docs/concepts/workloads/autoscaling/horizontal-pod-autoscale/)

### Verification and architecture evidence

`make k8s-verify` explicitly exercises the designated Kind environment. Use a short-lived Kind-only fixture Job that invokes Ledger’s synthetic funding operation. This preserves the journal and projection path and adds no funding HTTP route. Run the synthetic transfer with the explicitly enabled event path and verify its journal, outbox event, and both consumer effects under the same event identity. Keep Payment and Risk simulators outside the baseline. Use Job and Kubernetes conditions, broker observations, and independent PostgreSQL reads to verify actual outcomes. Include negative credentials, wrong context, Kafka partition mismatch, failed migration, compatibility refusal, supported rollback, broker and database probe behavior, rolling traffic, HPA, and retention across app reinstall.

Record the effective chart, settings, scope, commands, results, and remaining limitations. Propose a deployment ADR linked to the existing modular monolith, foundation, and recovery decisions. Update the affected Mermaid deployment and release workflows from actual configuration and observed tests. Record learning independently and leave learner evidence pending.

## Risks and trade-offs

- The local cluster demonstrates app- and worker-level recovery with shared dependencies. A single PostgreSQL instance and broker limit the supported failure and availability claims.
- The migration gate depends on a compatibility record scoped to the actual revisions. Readiness probes provide separate rollout evidence.
- Two independent releases make app rollback safe for infrastructure state. Cluster deletion still removes cluster-local resources.
- HPA changes database demand as well as pod count. Capacity validation must include the Kafka consumer pools and release overlap.
