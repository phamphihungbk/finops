package com.finops.payment

import com.finops.payment.internal.ProviderStatus
import com.finops.payment.internal.ProviderSubmission
import com.finops.payment.internal.SimulatedPaymentProvider
import com.finops.payment.internal.SubmissionStep
import com.finops.shared.Currency
import com.finops.shared.Money
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

internal class SimulatedPaymentProviderTest {
  private val intent = ProviderIntent("synthetic-beneficiary", Money.of("4.25", Currency.EUR))

  @Test
  fun `each known initial outcome returns revision one and exact intent`() {
    for (outcome in ProviderOutcome.entries) {
      val id = key()
      val provider = SimulatedPaymentProvider(mapOf(id to listOf(SubmissionStep.Execute(outcome))))
      val expected = PaymentObservation.Snapshot(id, 1, intent, outcome)
      assertThat(provider.submit(id, intent)).isEqualTo(ProviderSubmission.Confirmed(expected))
      assertThat(provider.status(id)).isEqualTo(ProviderStatus.Found(expected))
      assertThat(provider.submit(id, intent)).isEqualTo(ProviderSubmission.Confirmed(expected))
    }
  }

  @Test
  fun `only an explicit step advances pending and a second terminal transition is refused`() {
    for (terminal in listOf(ProviderOutcome.SUCCEEDED, ProviderOutcome.REJECTED)) {
      val id = key()
      val provider = SimulatedPaymentProvider(mapOf(id to listOf(SubmissionStep.Execute(ProviderOutcome.PENDING))))
      val pending = PaymentObservation.Snapshot(id, 1, intent, ProviderOutcome.PENDING)
      assertThat(provider.submit(id, intent)).isEqualTo(ProviderSubmission.Confirmed(pending))
      assertThat(provider.status(id)).isEqualTo(ProviderStatus.Found(pending))
      assertThat(provider.submit(id, intent)).isEqualTo(ProviderSubmission.Confirmed(pending))
      assertThatThrownBy {
        provider.advance(id, ProviderOutcome.PENDING)
      }.isInstanceOf(IllegalArgumentException::class.java)
      val completed = pending.copy(revision = 2, outcome = terminal)
      assertThat(provider.advance(id, terminal)).isEqualTo(completed)
      assertThatThrownBy { provider.advance(id, terminal) }.isInstanceOf(IllegalArgumentException::class.java)
      assertThat(provider.status(id)).isEqualTo(ProviderStatus.Found(completed))
      assertThat(provider.submit(id, intent)).isEqualTo(ProviderSubmission.Confirmed(completed))
    }
  }

  @Test
  fun `timeout before execution binds the key and looks identical to losing an executed response`() {
    val before = key()
    val after = key()
    val provider = SimulatedPaymentProvider(
      mapOf(
        before to listOf(SubmissionStep.TimeoutBeforeExecution, SubmissionStep.Execute(ProviderOutcome.SUCCEEDED)),
        after to listOf(SubmissionStep.LoseResponseAfterExecution(ProviderOutcome.SUCCEEDED)),
      ),
    )
    val first = provider.submit(before, intent)
    assertThat(first).isEqualTo(ProviderSubmission.Ambiguous).isEqualTo(provider.submit(after, intent))
    assertThat(provider.status(before)).isEqualTo(ProviderStatus.NotExecuted)
    val executed = PaymentObservation.Snapshot(after, 1, intent, ProviderOutcome.SUCCEEDED)
    assertThat(provider.status(after)).isEqualTo(ProviderStatus.Found(executed))
    for (changed in listOf(
      intent.copy(beneficiaryReference = "other"),
      intent.copy(amount = Money.of("4.26", Currency.EUR)),
      intent.copy(amount = Money.ofMinorUnits(425, Currency.JPY)),
    )) {
      assertThat(provider.submit(before, changed)).isEqualTo(ProviderSubmission.IntentConflict)
      assertThat(provider.submit(after, changed)).isEqualTo(ProviderSubmission.IntentConflict)
    }
    assertThat(provider.status(before)).isEqualTo(ProviderStatus.NotExecuted)
    assertThat(provider.submit(after, intent)).isEqualTo(ProviderSubmission.Confirmed(executed))
    val retry = PaymentObservation.Snapshot(before, 1, intent, ProviderOutcome.SUCCEEDED)
    assertThat(provider.submit(before, intent)).isEqualTo(ProviderSubmission.Confirmed(retry))
    assertThat(provider.submit(before, intent)).isEqualTo(ProviderSubmission.Confirmed(retry))
    assertThat(SimulatedPaymentProvider(emptyMap()).status(after)).isEqualTo(ProviderStatus.NotExecuted)
  }

  @Test
  fun `matching concurrent submissions share a single configured execution`() {
    val id = key()
    val provider = SimulatedPaymentProvider(mapOf(id to listOf(SubmissionStep.Execute(ProviderOutcome.PENDING))))
    val start = CountDownLatch(1)
    val expected = ProviderSubmission.Confirmed(PaymentObservation.Snapshot(id, 1, intent, ProviderOutcome.PENDING))
    Executors.newFixedThreadPool(2).use { executor ->
      val submits = List(2) {
        executor.submit<ProviderSubmission> {
          check(start.await(5, SECONDS))
          provider.submit(id, intent)
        }
      }
      start.countDown()
      assertThat(submits.map { it.get(5, SECONDS) }).containsExactly(expected, expected)
    }
  }

  private fun key() = ProviderRequestId(UUID.randomUUID())
}
