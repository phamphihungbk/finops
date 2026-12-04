package com.finops.payment

import com.finops.ledger.PaymentEffect
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest(properties = ["spring.flyway.target=15", "finops.payment.settlement.enabled=true"])
internal class PaymentEffectMigrationTest : SettlementFixture() {
  @Autowired private lateinit var dataSource: DataSource

  @Test
  fun `PS-32 V16 preserves unapplied terminal evidence, active holds and journal history`() {
    val success = observed(ProviderOutcome.SUCCEEDED)
    val rejection = observed(ProviderOutcome.REJECTED)
    val snapshot = financial.capture()
    val before = listOf(success, rejection).associate { it.id to row(it.id) }
    val holds = listOf(success, rejection).associate { it.id to hold(it.id) }
    Flyway.configure().dataSource(dataSource).defaultSchema("finops").target("16").load().migrate()
    assertThat(financial.capture()).isEqualTo(snapshot)
    for (payment in listOf(success, rejection)) {
      assertThat(row(payment.id)).isEqualTo(before[payment.id])
      assertThat(hold(payment.id)).isEqualTo(holds[payment.id])
    }
    assertThat(apply(success)).isInstanceOf(PaymentEffect.Settled::class.java)
    assertThat(apply(rejection)).isEqualTo(PaymentEffect.Released)
  }
}
