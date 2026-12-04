package com.finops.payment

import com.finops.ledger.PaymentEffect
import com.finops.ledger.ReservationResult
import com.finops.transfer.TransferCommand
import com.finops.transfer.TransferResult
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import

@SpringBootTest(properties = ["spring.flyway.target=19", "finops.payment.settlement.enabled=true"])
@Import(RiskTestWiring::class)
internal class RiskCutoverTest : SettlementFixture() {
  @Autowired private lateinit var source: DataSource

  @Test
  fun `RA-43 RA-44 RA-45 RA-46 upgrade starts usage at zero and durable pause preserves old and new work`() {
    val old = transfer()
    val key = UUID.randomUUID()
    val committed = transfers.execute(actor, old, key) as TransferResult.Completed
    val inFlight = observed(ProviderOutcome.SUCCEEDED)
    val existingHold = hold(inFlight.id)
    Flyway.configure().dataSource(source).defaultSchema("finops").target("20").load().migrate()
    assertThat(hold(inFlight.id)).isEqualTo(existingHold)
    stageCutover()
    assertThat(
      transfers.execute(actor, transfer(), UUID.randomUUID()),
    ).isEqualTo(TransferResult.Rejection.RISK_UNAVAILABLE)
    observer.update("update finops_risk.test_clock set moment = ?", RISK_TEST_TIME.atOffset(ZoneOffset.UTC))
    pause(false)
    assertThat(chargeCount()).isZero()
    RiskTestWiring.client = null
    val newPayment = created(funded(10_000), money(2_000))
    assertThat(payments.reserve(actor, newPayment.id, newPayment.version))
      .isEqualTo(ReservationResult.Rejection.RISK_UNAVAILABLE)
    assertThat(hold(newPayment.id)).isNull()
    verifyActiveAndPaused(old, key, committed, inFlight)
  }

  private fun verifyActiveAndPaused(
    old: TransferCommand,
    key: UUID,
    committed: TransferResult.Completed,
    inFlight: PaymentIntent,
  ) {
    RiskSimulatorProcess().use { simulator ->
      RiskTestWiring.client = simulator.client(budget)
      try {
        assertThat(
          transfers.execute(actor, transfer(), UUID.randomUUID()),
        ).isInstanceOf(TransferResult.Completed::class.java)
        assertThat(chargeCount()).isEqualTo(1)
        pause(true)
        observer.update(
          "update finops_risk.test_clock set moment = ?",
          RISK_TEST_TIME.minusSeconds(86_400).atOffset(ZoneOffset.UTC),
        )
        assertThat(observer.queryForObject("select finops_risk.is_active()", Boolean::class.java)).isTrue()
        assertThat(transfers.execute(actor, transfer(), UUID.randomUUID()))
          .isEqualTo(TransferResult.Rejection.RISK_UNAVAILABLE)
        val replay = transfers.execute(actor, old, key) as TransferResult.Completed
        assertThat(replay.replayed).isTrue()
        assertThat(replay.transfer.id).isEqualTo(committed.transfer.id)
        assertThat(apply(inFlight)).isInstanceOf(PaymentEffect.Settled::class.java)
        assertThat(chargeCount()).isEqualTo(1)
      } finally {
        RiskTestWiring.client = null
      }
    }
  }

  private fun stageCutover() {
    observer.execute(
      """
      create table finops_risk.test_clock(moment timestamptz not null);
      insert into finops_risk.test_clock values ('2035-09-09 23:59:59Z');
      create or replace function finops_risk.risk_now() returns timestamptz language sql volatile
        set search_path = pg_catalog as 'select moment from finops_risk.test_clock';
      select finops_risk.set_policy('EUR', 100000, 100000);
      """.trimIndent(),
    )
    observer.queryForList("select finops_risk.provision_key(?, ?)", RISK_TEST_KEY, RISK_TEST_SECRET)
    pause(true)
  }

  private fun pause(paused: Boolean) {
    val boundary = Instant.parse("2035-09-10T00:00:00Z").atOffset(ZoneOffset.UTC)
    observer.queryForList("select finops_risk.set_activation(?, ?)", boundary, paused)
  }

  private fun chargeCount() = observer.queryForObject("select count(*) from finops_risk.charge", Long::class.java)

  private fun transfer() = TransferCommand(funded(10_000), active(), money(2_000), UUID.randomUUID())
}
