package com.finops.payment

import com.finops.payment.internal.recovery.PaymentRecoveryWorker
import com.finops.payment.internal.recovery.RecoverySettings
import com.finops.payment.internal.recovery.RecoveryStore
import com.finops.transfer.TransferResult
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import

@SpringBootTest(properties = ["test.phase62.preservation=true", "finops.payment.settlement.enabled=true"])
@Import(RiskTestWiring::class)
internal class RiskPreservationTest : RiskAssessmentFixture() {
  @Autowired private lateinit var recoveryStore: RecoveryStore

  @Test
  fun `RA-03 an exhausted synthetic JPY budget is independent of the same customer's active EUR budget`() =
    useSimulator {
      policy(2_000, 2_000, "EUR")
      policy(1, 1, "JPY")
      // Existing customer accounts and outbound payments support EUR only.
      observer.update("insert into finops_risk.daily_usage values (?, 'JPY', '2035-09-10', 1)", actor.value)
      assertThat(
        transfers.execute(actor, transfer(), UUID.randomUUID()),
      ).isInstanceOf(TransferResult.Completed::class.java)
      assertThat(charges().single()["currency"]).isEqualTo("EUR")
      assertThat(
        observer.queryForList(
          "select currency, used_minor from finops_risk.daily_usage where customer_id = ? order by currency",
          actor.value,
        ),
      ).containsExactly(
        mapOf("currency" to "EUR", "used_minor" to 2_000L),
        mapOf("currency" to "JPY", "used_minor" to 1L),
      )
    }

  @Test
  fun `RA-11 RA-46 recovery applies an admitted payment during a risk pause without spending again`() = useSimulator {
    val payment = observed(ProviderOutcome.SUCCEEDED)
    val original = charges().single()
    observer.execute("update finops_risk.activation set paused = true")
    observer.update(
      """
      update finops.payment_recovery set state = 'READY', dispatch_until = null, next_eligible_at = '-infinity'
      where payment_id = ?
      """.trimIndent(),
      payment.id.value,
    )
    val calls = RiskTestWiring.calls.get()
    PaymentRecoveryWorker(recoveryStore, RecoverySettings(), null, true).poll()
    assertThat(row(payment.id)["lifecycle"]).isEqualTo("SETTLED")
    assertFunds(payment.sourceAccount, 2_000, 2_000)
    assertThat(charges()).containsExactly(original)
    assertThat(RiskTestWiring.calls.get()).isEqualTo(calls)
  }
}
