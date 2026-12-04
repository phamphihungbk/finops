# Phase 5.3 learning — Simulated provider integration

Learner evidence is pending. See the [phase record](../phases/5.3.md).

## Walkthrough

1. Follow [PaymentSubmissionService](../../src/main/kotlin/com/finops/payment/internal/provider/PaymentSubmissionService.kt) from fail-fast admission through pinning, committed start, retry, and evidence recording.
2. Inspect [V15](../../src/main/resources/db/migration/V15__simulated_provider_submission.sql). The Payment row distinguishes an allocated send, the provider revision, and the latest ambiguous attempt. Compare the start lock order with the evidence transaction's Payment-only lock.
3. Follow the [HTTP client](../../src/main/kotlin/com/finops/payment/internal/provider/SimulatorHttpClient.kt) through its bounded wait and interruption path. JDBC remains thread-bound and synchronous. Compare a future cancellation with coroutine cancellation. In either model a caller can stop waiting after the remote operation has started.
4. Trace [simulator dispatch](../../src/main/kotlin/com/finops/payment/internal/provider/SimulatorServer.kt) from authentication to the instance check and request binding. A UUID from a restarted process cannot establish continuity with the prior bindings.
5. Read the [fault integration suite](../../src/test/kotlin/com/finops/payment/ProviderFailureIntegrationTest.kt). Compare what the application may conclude from a validated response, an uncertain response, and an evidence storage error.

## Exercises

- Run `./gradlew test --tests '*ProviderIntegrationTest'`. Use the HTTP barrier to inspect the committed attempt from a second PostgreSQL session. Try to take the Account and Payment locks independently while the request waits. Explain the observed lock availability.
- Compare the two scripted timeout windows in the [simulator fixture](../../src/test/kotlin/com/finops/payment/SimulatorProcessFixture.kt). Read status using the pinned ID after both. Explain why Phase 5.3 leaves the hold active even when the status adapter determines the difference.
- Change a known response field in the isolated HTTP fixture and trace the rejection through the strict codec. Inspect the database to distinguish confirmed evidence from recorded ambiguity.
- Shorten the submission budget in the deadline test and identify which preparation steps consume it. Observe the attempt counter when expiry wins before handoff.
- Compare the use of a bounded semaphore and asynchronous HTTP with a coroutine-based design using `coroutineScope` and cancellation. Identify which part of the database flow would still own a synchronous thread-bound connection.

## Knowledge check

1. Why does the provider attempt counter prove allocation while saying nothing about execution?
2. Which locks prevent cancellation and start from both winning?
3. Why is a preflight identity lookup alone insufficient to fence a retry?
4. Which HTTP results allow another attempt under the same pin?
5. When should caller cancellation be recorded as ambiguous?
6. Why does the evidence transaction use the current locked version?
7. How do a deadline, caller cancellation, and a failed local evidence write differ at the provider boundary?
