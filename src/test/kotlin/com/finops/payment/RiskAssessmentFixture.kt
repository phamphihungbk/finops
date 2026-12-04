package com.finops.payment

import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.risk.RiskEnvelope
import com.finops.risk.RiskRequest
import com.finops.risk.RiskReservation
import com.finops.risk.RiskTransfer
import com.finops.risk.internal.RiskDecisionClient
import com.finops.risk.internal.riskJson
import com.finops.transfer.TransferCommand
import com.finops.transfer.TransferResult
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.TransactionExecutionListener

@TestConfiguration(proxyBeanMethods = false)
internal class RiskTestWiring {
  @Bean
  fun testRiskDecisionClient(): RiskDecisionClient = RiskDecisionClient { request ->
    calls.incrementAndGet()
    client?.decide(request)
  }

  companion object {
    val calls = AtomicInteger()

    @Volatile
    var client: RiskDecisionClient? = null
  }
}

@SpringBootTest(properties = ["test.phase62=true", "finops.payment.settlement.enabled=true"])
@Import(RiskTestWiring::class)
internal abstract class RiskAssessmentFixture : SettlementFixture() {
  @BeforeEach
  fun setupRisk() {
    RiskTestWiring.calls.set(0)
    RiskTestWiring.client = null
    observer.execute(
      """
      truncate finops_risk.charge, finops_risk.required_admission, finops_risk.daily_usage,
        finops_risk.key_audit, finops_risk.verifier_key, finops_risk.policy_head, finops_risk.policy_version,
        finops_risk.activation_audit;
      create table if not exists finops_risk.test_clock (moment timestamptz not null);
      truncate finops_risk.test_clock;
      create or replace function finops_risk.risk_now() returns timestamptz language sql volatile
        set search_path = pg_catalog as 'select moment from finops_risk.test_clock';
      update finops_risk.activation set starts_at = '2035-09-10 00:00:00Z', paused = false, activated = true
      """.trimIndent(),
    )
    time(RISK_TEST_TIME)
    policy(100_000, 100_000)
    provision(RISK_TEST_KEY)
  }

  protected fun time(instant: Instant) {
    val at = instant.atOffset(ZoneOffset.UTC)
    if (observer.update("update finops_risk.test_clock set moment = ?", at) == 0) {
      observer.update("insert into finops_risk.test_clock values (?)", at)
    }
  }

  protected fun policy(each: Long, daily: Long, code: String = "EUR"): Long = checkNotNull(
    observer.queryForObject("select finops_risk.set_policy(?, ?, ?)", Long::class.java, code, each, daily),
  )

  protected fun provision(key: UUID) {
    observer.queryForList("select finops_risk.provision_key(?, ?)", key, RISK_TEST_SECRET)
  }

  protected fun reserveIntent(amount: Long = 2_000, source: AccountId = funded(20_000)) = created(source, money(amount))

  protected fun transfer(source: AccountId = funded(20_000), amount: Long = 2_000) =
    TransferCommand(source, active(), money(amount), UUID.randomUUID())

  protected fun transferRisk(command: TransferCommand, key: UUID, customer: CustomerId = actor) = RiskRequest.transfer(
    customer.value,
    command.amount,
    RiskTransfer(command.source.value, command.destination.value, command.reference, key),
  )

  protected fun reserveRisk(payment: PaymentIntent) = RiskRequest.reservation(
    actor.value,
    payment.intent.amount,
    RiskReservation(payment.id.value, payment.sourceAccount.value, payment.intent.beneficiaryReference),
  )

  protected fun envelopeJson(envelope: RiskEnvelope) = riskJson.writeValueAsString(envelope)

  protected fun useSimulator(
    mode: String = "NORMAL",
    timeout: Duration = budget,
    action: (RiskSimulatorProcess) -> Unit,
  ) {
    RiskSimulatorProcess(mode).use { simulator ->
      RiskTestWiring.client = simulator.client(timeout)
      try {
        action(simulator)
      } finally {
        RiskTestWiring.client = null
      }
    }
  }

  protected fun charges(): List<Map<String, Any?>> =
    observer.queryForList("select * from finops_risk.charge order by admitted_at, operation_id")

  protected fun usage(): List<Long> = observer.queryForList(
    "select used_minor from finops_risk.daily_usage order by budget_day, customer_id",
    Long::class.java,
  )

  protected fun assertReplay(original: TransferResult.Completed, replay: TransferResult.Completed) {
    assertThat(replay.replayed).isTrue()
    assertThat(replay.response.status).isEqualTo(original.response.status)
    assertThat(replay.response.location).isEqualTo(original.response.location)
    org.assertj.core.api.Assertions.assertThat(riskJson.readTree(replay.response.body))
      .isEqualTo(riskJson.readTree(original.response.body))
  }

  protected fun withRiskRoles(action: (Map<String, String>) -> Unit) {
    val password = "phase62-test"
    val roles = listOf("runtime_role", "policy_admin", "key_admin", "activation_admin")
      .associateWith { "risk_" + UUID.randomUUID().toString().replace("-", "") }
    try {
      roles.values.forEach { observer.execute("create role $it login password '$password'") }
      for (script in listOf("ledger", "balance-reservations", "outbox", "risk")) {
        val template = Files.readAllLines(Path.of("scripts/grant-$script-runtime.sql"))
          .filterNot { it.startsWith("\\set") }.joinToString("\n")
        val sql = roles.entries.fold(template) { current, (name, role) -> current.replace(":\"$name\"", role) }
        observer.execute(sql)
      }
      action(roles)
    } finally {
      roles.values.forEach {
        observer.execute("drop owned by $it")
        observer.execute("drop role if exists $it")
      }
    }
  }

  protected fun withRiskJdbc(role: String, action: (JdbcTemplate) -> Unit) {
    val source = DriverManagerDataSource(checkNotNull(observerSource.url), role, "phase62-test")
    action(JdbcTemplate(source))
  }

  protected fun <T> listen(listener: TransactionExecutionListener, action: () -> T): T {
    val previous = manager.transactionExecutionListeners.toList()
    manager.setTransactionExecutionListeners(previous + listener)
    return try {
      action()
    } finally {
      manager.setTransactionExecutionListeners(previous)
    }
  }
}
