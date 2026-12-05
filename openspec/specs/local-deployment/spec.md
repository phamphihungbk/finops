# local-deployment Specification

## Purpose

Provide reproducible Compose and Kind developer workflows for the FinOps modular monolith. Verify multi-instance deployment while preserving the existing financial, delivery, and recovery contracts.

## Requirements

### Requirement: The Makefile preserves the Compose development workflow

The root Makefile SHALL delegate to the existing tools. Local targets SHALL operate without Kubernetes tooling. Setup SHALL validate local prerequisites and create a reusable, gitignored environment file with restricted permissions and a stable synthetic signing key. Compose shutdown SHALL preserve PostgreSQL data.

#### Scenario: KD-01 Fresh local setup creates a protected environment file

- **WHEN** a developer runs setup from a fresh clone with Java 21, a running Docker engine, and Compose
- **THEN** setup creates a gitignored owner-only environment file with a development signing key and Kubernetes tooling is unnecessary

#### Scenario: KD-02 Local setup is repeated

- **WHEN** setup runs again with an existing valid local environment file
- **THEN** the signing key and developer settings are preserved

#### Scenario: KD-03 A required local prerequisite is missing

- **WHEN** setup or local prerequisite checks run without a required tool or usable Docker engine
- **THEN** the command reports the missing prerequisite and exits before starting infrastructure

#### Scenario: KD-04 The existing application runs against healthy Compose PostgreSQL

- **WHEN** a developer invokes the local startup target
- **THEN** it waits for Compose PostgreSQL and starts the existing Gradle application with the local profile and its saved settings

#### Scenario: KD-05 Compose infrastructure is stopped and restarted

- **WHEN** the developer uses the ordinary Compose shutdown target and starts PostgreSQL again
- **THEN** the developer database remains available with its previous data

#### Scenario: KD-06 Build and verification targets use the existing Gradle workflow

- **WHEN** a developer runs the Makefile build, test, or quality targets
- **THEN** they delegate to the Gradle wrapper using the established build and test workflow

### Requirement: Kind commands are scoped and the runtime image uses the host build

The image target SHALL package the host-produced Gradle executable JAR into a Java 21 runtime image. Kind and Helm targets SHALL use the named Kind cluster and dedicated namespace explicitly. App removal and cluster deletion SHALL be separate operations.

#### Scenario: KD-07 A developer builds and loads a runtime image

- **WHEN** the image build and load targets run
- **THEN** the host Gradle wrapper produces the executable JAR using the existing generation path, a tagged runtime image packages that JAR, and Kind loads that tag into the named cluster

#### Scenario: KD-08 The active kubectl context belongs to a different cluster

- **WHEN** a developer runs a FinOps Kubernetes target from a shell whose active context points elsewhere
- **THEN** the operation targets the verified FinOps Kind context and namespace or fails without mutating another cluster

#### Scenario: KD-09 Cluster deletion is invoked

- **WHEN** a developer explicitly runs the cluster deletion target
- **THEN** it removes only the named FinOps Kind cluster

### Requirement: Infrastructure, credentials, and Kafka state have an independent lifecycle

Kind SHALL run PostgreSQL and authenticated Kafka in a separate infrastructure Helm release. Kind-only credentials SHALL be generated on first setup and reused across FinOps reinstalls. Secret values SHALL stay outside tracked configuration. The Kafka bootstrap Job SHALL verify the existing topic and ACLs before FinOps rollout and preserve broker data and group offsets.

#### Scenario: KD-10 A fresh Kind environment is created

- **WHEN** the developer runs `make k8s-up` for the first time
- **THEN** the named cluster provisions the independent infrastructure release and scoped Secrets, and finite startup and bootstrap checks complete before FinOps rollout

#### Scenario: KD-11 A FinOps install is repeated with existing infrastructure

- **WHEN** the developer reruns `make k8s-up` with the Kind environment already initialized
- **THEN** existing Secret values and infrastructure data are preserved

#### Scenario: KD-12 The Kafka bootstrap Job provisions or verifies permissions

- **WHEN** the bootstrap Job runs against the provisioned broker
- **THEN** it creates or verifies the declared transfer topic and ACLs under its broker-admin identity, preserving the publisher’s write authority and the consumers’ distinct read identities and groups

#### Scenario: KD-13 Kafka bootstrap is repeated

- **WHEN** the topic already has the declared partition count and contains retained records and committed consumer offsets
- **THEN** bootstrap succeeds and those records and offsets remain intact

#### Scenario: KD-14 The existing topic has a different partition count

- **WHEN** the bootstrap Job finds the transfer topic with a different partition count
- **THEN** the Job fails, existing records and offsets are preserved, and FinOps rollout is blocked

#### Scenario: KD-15 FinOps is uninstalled and reinstalled

- **WHEN** `make undeploy` removes the FinOps release and it is later reinstalled
- **THEN** the infrastructure release, PostgreSQL data, Kafka records, valid committed offsets, and Kind Secrets are preserved

### Requirement: Kind smoke traffic uses explicit synthetic authentication

The Kind development profile SHALL use short-lived synthetic JWTs and a signing key read from a shared Kubernetes Secret. FinOps SHALL serve through a ClusterIP Service with loopback port-forward access for developers. The profile SHALL be explicit and preserve the trusted issuer requirements of shared environments.

#### Scenario: KD-16 A valid synthetic JWT is used against both FinOps replicas

- **WHEN** a developer obtains a short-lived token signed with the Kind Secret and reaches the app through the Kind access path
- **THEN** both replicas validate the token and the normal owner and scope checks apply

#### Scenario: KD-17 Authentication fails within the Kind environment

- **WHEN** the client submits a missing, invalid, or expired token, or lacks authority over the requested account
- **THEN** the established authorization behavior applies and the request produces no financial effect

### Requirement: Deployment is gated by schema compatibility and verified migration

`make deploy` SHALL wait for a release-scoped migration and grants Job before app rollout. The Job SHALL use a migration identity separate from runtime identities. Kubernetes app pods SHALL start with Flyway disabled. A schema change over an existing release SHALL require an explicit compatibility record for the running revision and target schema.

#### Scenario: KD-18 A fresh deployment needs database migrations and grants

- **WHEN** the first deploy starts with provisioned infrastructure
- **THEN** the migration and grants Job completes using its dedicated credentials before app rollout, and app pods start with restricted runtime credentials and Flyway disabled

#### Scenario: KD-19 A schema upgrade has a matching compatibility record

- **WHEN** a deploy targets a new schema over an existing release and its compatibility record covers the running revision and exact target
- **THEN** the compatibility preflight permits migration and rollout waits for the Job to succeed

#### Scenario: KD-20 A compatibility record is missing or does not match

- **WHEN** a deploy would change the schema over an existing release without a valid matching compatibility record
- **THEN** it stops before migration or app replacement and identifies the need for the separately approved cutover

#### Scenario: KD-21 The migration or grants Job fails

- **WHEN** the Job fails, times out, or cannot establish success
- **THEN** the deployment reports the failure and leaves the existing app revision serving without replacing its pods

#### Scenario: KD-22 Kubernetes application pods restart

- **WHEN** FinOps pods start or restart after the Job has completed
- **THEN** the pods use runtime roles and issue no Flyway migration or grant operation

### Requirement: Rollout failure restores a compatible previous app revision

The deployment workflow SHALL wait for the requested app revision to become ready. On failed rollout it SHALL restore a preceding revision only when that revision is compatible with the applied schema. Rollback SHALL preserve applied migrations, grants, infrastructure, and retained state.

#### Scenario: KD-23 A rollout fails with a compatible previous revision

- **WHEN** the requested revision cannot become ready and the preceding app revision is compatible with the applied schema
- **THEN** deployment restores the preceding app revision and retains database changes, infrastructure, and persisted data

#### Scenario: KD-24 A rollout fails without an eligible previous revision

- **WHEN** the first app install fails or no compatible previous revision is available
- **THEN** deployment reports the failed rollout without restoring an incompatible revision or reverting the infrastructure or schema

### Requirement: FinOps probes distinguish initialization, readiness, and liveness

The FinOps chart SHALL provide separate startup, readiness, and liveness probes. Readiness SHALL include application readiness and PostgreSQL connectivity. Liveness SHALL reflect process health. Kafka outages SHALL leave readiness and liveness unaffected.

#### Scenario: KD-25 Startup takes time

- **WHEN** FinOps is initializing
- **THEN** the startup probe gives initialization its own budget and the pod serves traffic only after it becomes ready

#### Scenario: KD-26 PostgreSQL becomes unavailable

- **WHEN** a running pod loses PostgreSQL connectivity
- **THEN** it becomes unready while its process remains live, and it can become ready again after connectivity recovers

#### Scenario: KD-27 Kafka becomes unavailable

- **WHEN** the broker stops responding while PostgreSQL and the app remain healthy
- **THEN** FinOps remains ready and live, and a committed transfer retains its completion event for later delivery

### Requirement: The Kind workload rolls and scales within its connection budget

FinOps SHALL run two baseline replicas behind the ClusterIP Service with `maxUnavailable: 0` and `maxSurge: 1`. The workload SHALL set CPU and memory requests and limits and allow graceful termination. The opt-in CPU autoscaling profile SHALL use two to three replicas and validate the PostgreSQL connection budget for four rollout pods plus migration and operator capacity.

#### Scenario: KD-28 A compatible revision rolls out under traffic

- **WHEN** the developer sends continuous traffic through the ClusterIP Service during a rolling update
- **THEN** requests continue to be served while replacement pods become ready and terminating pods drain within their configured budget

#### Scenario: KD-29 In-flight event work is interrupted during pod replacement

- **WHEN** a terminating pod leaves an outbox claim or consumer acknowledgment unfinished
- **THEN** existing lease or redelivery mechanisms recover the work and preserve one financial effect and one effect per consumer

#### Scenario: KD-30 The opt-in profile scales out and back in

- **WHEN** CPU load rises and falls with resource metrics available
- **THEN** FinOps scales between two and three replicas and returns to a ready baseline after load subsides

#### Scenario: KD-31 Configured pools exceed the connection budget

- **WHEN** the proposed configuration cannot fit enabled pools for four pods plus migration and operator capacity
- **THEN** it fails verification without accepting the unsupported autoscaling or rollout configuration

### Requirement: The Kind acceptance workflow verifies a committed synthetic transfer end to end

`make k8s-verify` SHALL run explicitly against the named Kind environment. Its baseline SHALL use a short-lived Kind-only Job that funds a synthetic account via Ledger’s existing operation. The baseline SHALL verify the committed transfer and both Kafka consumer effects. Payment and Risk simulators SHALL remain outside this baseline. The existing Gradle CI workflow SHALL remain available.

#### Scenario: KD-32 The smoke workflow prepares funded accounts

- **WHEN** the developer explicitly starts the smoke test
- **THEN** the fixture Job creates the required synthetic funding through the Ledger journal and projection without adding a funding endpoint

#### Scenario: KD-33 One authenticated synthetic transfer reaches both groups

- **WHEN** the smoke workflow completes one transfer through the ClusterIP Service
- **THEN** the transfer and its outbox event commit, Kafka delivers the event, and Transfer Completion and Notifications each persist one effect tied to the same event

#### Scenario: KD-34 The Kind acceptance command is invoked

- **WHEN** a developer runs `make k8s-verify` against the designated environment
- **THEN** it reports observable results for the transfer, probes, rolling update, scaling, and reinstall retention, and returns a failure result when any required check fails

#### Scenario: KD-35 The existing Gradle CI runs independently

- **WHEN** the existing CI workflow runs with its normal build and container test prerequisites
- **THEN** it verifies the application without a Kind cluster or Kubernetes-specific tooling
