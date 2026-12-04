package com.finops.payment

import com.finops.payment.internal.provider.SubmissionPin
import com.finops.payment.internal.provider.SubmissionStore
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest(properties = ["spring.flyway.target=17", "finops.payment.settlement.enabled=true"])
internal class ReconciliationUpgradeTest : SettlementFixture() {
  @Autowired private lateinit var source: DataSource

  @Autowired private lateinit var submissions: SubmissionStore

  @Test
  fun `V17 handoff and original financial facts survive the upgrade without fabricated dispatch timing`() {
    val payment = observed(ProviderOutcome.SUCCEEDED)
    observer.update(
      "update finops.payment_recovery set state = 'RECONCILIATION', reason = 'EXHAUSTED', attempts = 8 " +
        "where payment_id = ?",
      payment.id.value,
    )
    val before = row(payment.id)
    val holdBefore = hold(payment.id)
    val booked = financial.capture()
    Flyway.configure().dataSource(source).defaultSchema("finops").target("19").load().migrate()
    assertThat(row(payment.id)).isEqualTo(before)
    assertThat(hold(payment.id)).isEqualTo(holdBefore)
    assertThat(financial.capture()).isEqualTo(booked)
    assertThat(observer.queryForList("select * from finops.payment_dispatch_timing")).isEmpty()
    val parked = observer.queryForMap(
      "select * from finops_reconciliation.work_status where payment_id = ?",
      payment.id.value,
    )
    assertThat(
      parked,
    ).containsEntry("attempts", 8).containsEntry("state", "RECONCILIATION").containsEntry("revision", 0L)
    val newPayment = reserved()
    val pin = SubmissionPin(newPayment, UUID.randomUUID())
    assertThat(submissions.start(pin, newPayment.version, budget, Duration.ofSeconds(30))).isEqualTo("STARTED")
    assertThat(submissions.closeDispatch(pin, budget)).isTrue()
    assertThat(
      observer.queryForMap("select * from finops.payment_dispatch_timing where payment_id = ?", newPayment.id.value),
    )
      .containsKeys("started_at", "closed_at")
  }
}
