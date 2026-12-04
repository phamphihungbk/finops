package com.finops.payment

import com.finops.payment.internal.provider.SubmissionPin
import com.finops.payment.internal.provider.SubmissionStore
import com.finops.payment.internal.recovery.PaymentRecoveryWorker
import java.util.UUID
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext

@SpringBootTest(properties = ["spring.flyway.target=16", "finops.payment.settlement.enabled=true"])
internal class PaymentRecoveryMigrationTest : SettlementFixture() {
  @Autowired private lateinit var dataSource: DataSource

  @Autowired private lateinit var context: ApplicationContext

  @Autowired private lateinit var submissions: SubmissionStore

  @Test
  fun `PR-04 PR-34 drained V16 history seeds unresolved work once and new writers commit windows`() {
    val started = reserved()
    assertThat(
      submissions.start(SubmissionPin(started, UUID.randomUUID()), started.version, budget),
    ).isEqualTo("STARTED")
    val terminal = observed(ProviderOutcome.SUCCEEDED)
    val reversed = settled()
    val verified = storedConfirmation(reversed)
    val ignored = reserved()
    val payments = listOf(started, terminal, reversed, ignored)
    val before = payments.associate { it.id to row(it.id) }
    val holds = payments.associate { it.id to hold(it.id) }
    val journal = financial.capture()
    val evidence = assertStoredReversal(reversed)
    assertThat(context.getBeansOfType(PaymentRecoveryWorker::class.java)).isEmpty()
    assertThat(observer.queryForObject("select to_regclass('finops.payment_recovery')", String::class.java)).isNull()
    Flyway.configure().dataSource(dataSource).defaultSchema("finops").target("17").load().migrate()
    val seeded = observer.queryForList("select * from finops.payment_recovery order by id")
    assertThat(
      seeded.map {
        it["payment_id"]
      },
    ).containsExactlyInAnyOrder(started.id.value, terminal.id.value, reversed.id.value)
    assertThat(seeded).allSatisfy {
      assertThat(it).containsEntry("dispatch_until", null).containsEntry("attempts", 0).containsEntry("state", "READY")
    }
    assertThat(seeded.single { it["payment_id"] == reversed.id.value }["kind"]).isEqualTo("REVERSAL")
    observer.execute("select finops.seed_payment_recovery()")
    assertThat(observer.queryForList("select * from finops.payment_recovery order by id")).isEqualTo(seeded)
    assertThat(payments.associate { it.id to row(it.id) }).isEqualTo(before)
    assertThat(payments.associate { it.id to hold(it.id) }).isEqualTo(holds)
    assertThat(financial.capture()).isEqualTo(journal)
    assertThat(assertStoredReversal(reversed)).isEqualTo(evidence)
    assertThat(confirmation.record(reversed.id, instance(reversed), verified, budget)).isEqualTo("ALREADY_RECORDED")

    assertUpgradedWriter()
  }

  private fun assertUpgradedWriter() {
    val newPayment = reserved()
    val pin = SubmissionPin(newPayment, UUID.randomUUID())
    assertThat(submissions.start(pin, newPayment.version, budget, budget)).isEqualTo("STARTED")
    assertThat(observer.queryForMap("select * from finops.payment_recovery where payment_id = ?", newPayment.id.value))
      .containsEntry("kind", "OUTCOME").containsEntry("attempts", 0).containsKey("dispatch_until")
    assertThat(submissions.closeDispatch(pin, budget)).isTrue()
  }
}
