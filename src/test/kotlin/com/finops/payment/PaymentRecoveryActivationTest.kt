package com.finops.payment

import com.finops.payment.internal.recovery.PaymentRecoveryWorker
import java.time.Duration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext

@SpringBootTest(
  properties = [
    "finops.payment.recovery.enabled=true",
    "finops.payment.recovery.poll-interval=20ms",
    "finops.payment.settlement.enabled=true",
  ],
)
internal class PaymentRecoveryActivationTest : PaymentRecoveryFixture() {
  @Autowired private lateinit var context: ApplicationContext

  @Test
  fun `PR-31 PR-32 activated scheduler applies terminal work while the disabled provider queue waits`() {
    assertThat(context.getBeansOfType(PaymentRecoveryWorker::class.java)).hasSize(1)
    val waiting = start().payment
    val succeeded = terminal(ProviderOutcome.SUCCEEDED)
    val deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos()
    while (work(succeeded)["state"] != "COMPLETE" && System.nanoTime() < deadline) Thread.sleep(25)
    assertThat(work(succeeded)).containsEntry("state", "COMPLETE").containsEntry("attempts", 1)
    assertThat(work(waiting)["attempts"]).isEqualTo(0)
    assertFunds(succeeded.sourceAccount, 2_000, 2_000)
    assertFunds(waiting.sourceAccount, 10_000, 2_000)
  }
}
