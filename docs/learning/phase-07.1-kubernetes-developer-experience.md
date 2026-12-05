# Phase 7.1 learning — Kubernetes and developer experience

Learner evidence pending.

## Walkthrough

- Trace `make k8s-up` from the host Gradle JAR to the node image cache. Locate the JAR checksum used for the tag and the migration digest used for compatibility. [Makefile](../../Makefile) · [Kind control script](../../scripts/kind-dev.sh)
- Trace kernel-level process termination from the Deployment's grace period through Spring's graceful HTTP shutdown and the delivery workers. Follow the recovery of a claim whose owning pod disappears. [App chart](../../deploy/charts/finops/templates/app.yaml) · [Spring settings](../../src/main/resources/application.yml) · [Delivery workflow](../architecture-workflows.md#publish-and-consume)
- Inspect how release Jobs use migration and provisioning roles. Compare these with the app's separate connection pools and the independently provisioned Kafka identities. [Migration Job](../../deploy/jobs/migrate.yaml) · [Kafka bootstrap](../../deploy/charts/finops-infra/templates/bootstrap.yaml)

## Exercises

1. Inspect rollout status and EndpointSlices during pod replacement while the ClusterIP receives requests. Record which condition controls endpoint membership and which controls process restart.
2. Trigger the connection-budget guard in a disposable cluster. Derive the largest runtime pool the environment could accept with two consumer pools and four rollout pods. Explain how PostgreSQL reserved connections affect the bound.
3. Compare Kafka topic end offsets, committed offsets, and PostgreSQL consumer receipts before and after removing and reinstalling FinOps. Explain why all three are relevant to the result.
4. Trigger a compatibility refusal using a test image with a different migration digest. Record which database and Kubernetes observations establish that no migration started.

## Knowledge check

1. What happens if a startup probe and a readiness probe fail on the same pod?
2. Which recovery facts survive SIGKILL before the publisher acknowledges its lease or the consumer commits its offset?
3. Why can a migration-safe app rollback still require a separately planned schema cutover?
4. Which requests and limits affect CPU HPA decisions, and which independently control connection capacity?
