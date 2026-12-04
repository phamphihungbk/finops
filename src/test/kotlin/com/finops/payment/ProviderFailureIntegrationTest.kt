package com.finops.payment

import com.finops.ledger.ReservationResult
import com.finops.payment.internal.PaymentTransition
import com.finops.payment.internal.provider.HttpFailure
import com.finops.payment.internal.provider.PaymentSubmissionService
import com.finops.payment.internal.provider.ProviderSettings
import com.finops.payment.internal.provider.SimulatorHttpClient
import com.finops.payment.internal.provider.SubmissionResult
import com.finops.payment.internal.provider.SubmissionStore
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener

internal class ProviderFailureIntegrationTest : BalanceReservationFixture() {
  @Autowired private lateinit var store: SubmissionStore

  @Test
  fun `PI-21 PI-22 PI-23 PI-33 only gateway allowlist retries within the attempt budget`() {
    for ((faults, attempts, terminal) in listOf(
      Triple("502,503,504", 3, HttpFailure.GATEWAY),
      Triple("503,401,502", 2, HttpFailure.AUTHENTICATION),
      Triple("500,502", 1, HttpFailure.HTTP_ERROR),
    )) {
      val payment = reserved()
      SimulatorProcess(payment.providerRequestId.value, faults = faults).use { simulator ->
        val result = service(simulator).submit(actor, payment.id, payment.version)
        assertThat(result).isEqualTo(SubmissionResult.ProviderFailure(terminal, attempts.toLong()))
        repeat(attempts) { simulator.awaitSubmit(payment.providerRequestId.value) }
        assertThat(simulator.receivedNothing()).isTrue()
        assertThat(row(payment.id)).containsEntry("submission_attempt", attempts.toLong())
        assertThat(hold(payment.id)).containsEntry("status", "ACTIVE")
      }
    }
  }

  @Test
  fun `PI-15 PI-22 malformed and mismatched HTTP snapshots leave confirmed evidence empty`() {
    for (fault in listOf("invalid", "mismatch")) {
      val payment = reserved()
      SimulatorProcess(payment.providerRequestId.value, faults = fault).use { simulator ->
        assertThat(service(simulator).submit(actor, payment.id, payment.version))
          .isEqualTo(SubmissionResult.ProviderFailure(HttpFailure.INVALID_RESPONSE, 1))
        simulator.awaitSubmit(payment.providerRequestId.value)
        assertThat(simulator.receivedNothing()).isTrue()
      }
      assertThat(repository.find(payment.id)?.providerEvidence).isNull()
      assertThat(hold(payment.id)).containsEntry("status", "ACTIVE")
    }
  }

  @Test
  fun `PI-23 PI-26 elapsed HTTP deadline retains ambiguity and cannot authorize an additional send`() {
    val payment = reserved()
    SimulatorProcess(payment.providerRequestId.value, faults = "stall,503").use { simulator ->
      val config = ProviderSettings(
        simulator.url,
        overall = Duration.ofSeconds(2),
        attempt = Duration.ofSeconds(2),
        maxAttempts = 3,
      )
      val result = service(simulator, config).submit(actor, payment.id, payment.version)
      assertThat(result).isEqualTo(SubmissionResult.ProviderFailure(HttpFailure.TIMEOUT, 1))
      simulator.awaitSubmit(payment.providerRequestId.value)
      assertThat(simulator.receivedNothing()).isTrue()
      assertThat(row(payment.id)).containsEntry("ambiguous_attempt", 1L).containsEntry("submission_attempt", 1L)
      assertThat(hold(payment.id)).containsEntry("status", "ACTIVE")
    }
  }

  @Test
  fun `PI-27 PI-28 PI-29 a newer validated response survives version change and stop at evidence commit`() {
    val payment = reserved()
    SimulatorProcess(UUID.randomUUID()).use { simulator ->
      Executors.newSingleThreadExecutor().use { worker ->
        val pending = worker.submit<SubmissionResult> { service(simulator).submit(actor, payment.id, payment.version) }
        simulator.awaitSubmit(payment.providerRequestId.value)
        val earlier = evidence(payment, 1, ProviderOutcome.PENDING)
        assertThat(transitions.record(payment.id, 2, earlier)).isEqualTo(PaymentTransition.Recorded)
        val listeners = manager.transactionExecutionListeners.toList()
        manager.setTransactionExecutionListeners(
          listeners + object : TransactionExecutionListener {
            override fun afterCommit(transaction: TransactionExecution, failure: Throwable?) {
              if (transaction.transactionName == "payment-provider-evidence") Thread.currentThread().interrupt()
            }
          },
        )
        try {
          simulator.continueSubmit("advanced")
          val confirmed = pending.get(8, SECONDS) as SubmissionResult.Confirmed
          assertThat(confirmed.snapshot.outcome).isEqualTo(ProviderOutcome.SUCCEEDED)
          assertThat(confirmed.snapshot.revision).isEqualTo(2)
        } finally {
          manager.setTransactionExecutionListeners(listeners)
        }
        assertThat(simulator.receivedNothing()).isTrue()
        val retained = row(payment.id)
        assertThat(transitions.record(payment.id, 2, earlier)).isEqualTo(PaymentTransition.Rejection.STALE_EVIDENCE)
        assertThat(row(payment.id)).isEqualTo(retained)
      }
    }
  }

  @Test
  fun `PI-30 PI-32 allocated ambiguity preserves confirmed evidence while unallocated attempts fail`() {
    val payment = reserved()
    SimulatorProcess(payment.providerRequestId.value, faults = "stall").use { simulator ->
      Executors.newSingleThreadExecutor().use { worker ->
        val config = ProviderSettings(simulator.url, maxAttempts = 1, attempt = Duration.ofSeconds(2))
        val result = worker.submit<SubmissionResult> {
          service(simulator, config).submit(actor, payment.id, payment.version)
        }
        simulator.awaitSubmit(payment.providerRequestId.value)
        val earlier = evidence(payment, 1, ProviderOutcome.PENDING)
        assertThat(transitions.record(payment.id, 2, earlier)).isEqualTo(PaymentTransition.Recorded)
        assertThat(transitions.record(payment.id, 3, PaymentObservation.Ambiguous(2)))
          .isEqualTo(PaymentTransition.Rejection.INVALID_INPUT)
        assertThat(result.get(8, SECONDS)).isEqualTo(SubmissionResult.ProviderFailure(HttpFailure.TIMEOUT, 1))
        assertThat(repository.find(payment.id)?.providerEvidence).isEqualTo(earlier)
        assertThat(row(payment.id)).containsEntry("ambiguous_attempt", 1L).containsEntry("submission_attempt", 1L)
      }
    }
  }

  private fun reserved(): PaymentIntent {
    val payment = created(funded(1000))
    check(payments.reserve(actor, payment.id, 0) is ReservationResult.Reserved)
    return checkNotNull(repository.find(payment.id))
  }

  private fun service(simulator: SimulatorProcess, config: ProviderSettings = ProviderSettings(simulator.url)) =
    PaymentSubmissionService(config, SimulatorHttpClient(config, FIXTURE_CREDENTIAL), store)
}
