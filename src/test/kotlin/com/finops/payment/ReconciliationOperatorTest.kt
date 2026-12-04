package com.finops.payment

import com.finops.payment.internal.recovery.PaymentRecoveryWorker
import com.finops.payment.internal.recovery.RecoverySettings
import com.finops.payment.internal.recovery.RecoveryStore
import com.finops.reconciliation.runReconciliationCli
import com.finops.shared.sqlState
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

internal class ReconciliationOperatorTest : PaymentReconciliationFixture() {
  @Autowired private lateinit var recovery: RecoveryStore

  @Test
  fun `RC-35 RC-36 isolated login roles enforce CLI permissions and audit the database identity`() {
    ReconciliationSimulator(base).use { simulator ->
      val parked = started(simulator).payment
      val target = park(parked)
      withRoles { roles ->
        val inspect = roles.getValue("inspect")
        runReconciliationCli(listOf("inspect", "handoffs"), credentials(inspect))
        runReconciliationCli(
          listOf(
            "disposition",
            UUID.randomUUID().toString(),
            "ACKNOWLEDGED",
            "WORK",
            target.toString(),
            "0",
            "read",
            "case",
          ),
          credentials(roles.getValue("disposition")),
        )
        assertInspection(inspect, roles.getValue("disposition"), target)
        withJdbc(roles.getValue("execute")) { runner ->
          denied { disposition(target, expected = 1, database = runner) }
          denied { runner.execute("select * from finops_reconciliation.page") }
        }
        withJdbc(roles.getValue("requeue")) { operator ->
          denied { operator.execute("select finops_reconciliation.attest_pin(gen_random_uuid(), null, null, null)") }
          denied { operator.execute("update finops.payment_recovery set state = 'READY'") }
        }
        assertThat(work(target)["state"]).isEqualTo("RECONCILIATION")
      }
    }
  }

  @Test
  fun `RC-35 authorized execution can capture and replay while inspection cannot`() {
    ReconciliationSimulator(base).use { simulator ->
      simulator.time(at(25))
      withRoles { roles ->
        val start = listOf("start", simulator.instance.toString(), window.start, window.end)
        denied { runReconciliationCli(start, credentials(roles.getValue("inspect"))) }
        val executor = credentials(roles.getValue("execute")) + mapOf(
          "FINOPS_RECONCILIATION_SIMULATOR_URL" to simulator.url.toString(),
          "FINOPS_SIMULATOR_EXPORT_CREDENTIAL" to RECON_EXPORT_TOKEN,
        )
        runReconciliationCli(start, executor)
        val run = observer.queryForMap(
          "select id, stage from finops_reconciliation.run where instance = ?",
          simulator.instance,
        )
        assertThat(run["stage"]).isEqualTo("COMPLETE")
        val replay = listOf("replay", run["id"].toString())
        runReconciliationCli(replay, credentials(roles.getValue("execute")))
        denied { runReconciliationCli(replay, credentials(roles.getValue("inspect"))) }
      }
    }
  }

  @Test
  fun `RC-37 RC-38 both operator commands are duplicate first and UUIDs bind the details`() {
    ReconciliationSimulator(base).use { simulator ->
      val payment = terminal(simulator)
      val target = park(payment)
      val mark = UUID.randomUUID()
      assertThat(disposition(target, id = mark)).isEqualTo("ESCALATED")
      assertThat(disposition(target, id = mark)).isEqualTo("ESCALATED")
      assertThat(disposition(target, id = mark, reason = "changed")).isEqualTo("COMMAND_CONFLICT")
      val release = UUID.randomUUID()
      assertThat(requeue(target, id = release, expected = 1)).isEqualTo("REQUEUED")
      assertThat(requeue(target, id = release, expected = 1)).isEqualTo("REQUEUED")
      assertThat(requeue(target, id = release, expected = 1, reason = "changed")).isEqualTo("COMMAND_CONFLICT")
      assertThat(
        observer.queryForList(
          "select result from finops_reconciliation.operator_audit where target = ?",
          String::class.java,
          target,
        ),
      ).containsExactlyInAnyOrder("ESCALATED", "REQUEUED")
    }
  }

  @Test
  fun `RC-39 two distinct commands racing one case revision preserve one state change`() {
    val target = park(observed(ProviderOutcome.SUCCEEDED))
    val barrier = CyclicBarrier(2)
    Executors.newFixedThreadPool(2).use { pool ->
      val pending = List(2) {
        pool.submit<String?> {
          barrier.await(10, SECONDS)
          disposition(target)
        }
      }
      assertThat(pending.map { it.get(10, SECONDS) }).containsExactlyInAnyOrder("ESCALATED", "STALE_CASE")
    }
    assertThat(
      observer.queryForList(
        "select result from finops_reconciliation.operator_audit where target = ?",
        String::class.java,
        target,
      ),
    ).containsExactlyInAnyOrder("ESCALATED", "STALE_CASE")
  }

  @Test
  fun `RC-40 RC-41 original pin availability and stored evidence gate a bounded cycle`() {
    ReconciliationSimulator(base).use { simulator ->
      val pending = started(simulator).payment
      val target = park(pending, "PIN_MISMATCH")
      assertThat(requeue(target)).isEqualTo("ORIGINAL_PIN_UNAVAILABLE")
      assertThat(requeue(target, attestation = pinProof(UUID.randomUUID()))).isEqualTo("ORIGINAL_PIN_UNAVAILABLE")
      val probe = PaymentStatusProbe(simulator.url, FIXTURE_CREDENTIAL, budget)
      val unavailable = probe.status(simulator.instance, pending.providerRequestId, pending.intent)
      assertThat(unavailable).isNotNull()
      assertThat(unavailable?.evidence).isNull()
      assertThat(requeue(target, attestation = pinProof(simulator.instance))).isEqualTo("REQUEUED")
      val released = observer.queryForMap(
        "select * from finops_reconciliation.recovery_release where work_id = ?",
        target,
      )
      assertThat(released).containsEntry("prior_attempts", 8).containsEntry("prior_reason", "PIN_MISMATCH")
      assertThat(work(target)).containsEntry("attempts", 0).containsEntry("state", "READY")
      assertThat(row(pending.id)["simulator_instance_id"]).isEqualTo(simulator.instance)
      assertFunds(pending.sourceAccount, 10_000, 2_000)

      val terminal = terminal(simulator)
      val conflict = park(terminal, "EVIDENCE_CONFLICT")
      assertThat(requeue(conflict, attestation = pinProof(simulator.instance))).isEqualTo("UNEXPLAINED_CONFLICT")
      assertThat(disposition(conflict)).isEqualTo("ESCALATED")
      assertThat(work(conflict)).containsEntry("attempts", 8).containsEntry("state", "RECONCILIATION")
      assertFunds(terminal.sourceAccount, 10_000, 2_000)
    }
  }

  @Test
  fun `RC-42 recorded reversals are requeued and applied without provider lookup`() {
    val payment = settled()
    storedConfirmation(payment)
    val target = park(payment, kind = "REVERSAL")
    assertThat(requeue(target)).isEqualTo("REQUEUED")
    observer.update("update finops.payment_recovery set next_eligible_at = '-infinity' where id = ?", target)
    PaymentRecoveryWorker(recovery, RecoverySettings(), null, true).poll()
    assertThat(work(target)["state"]).isEqualTo("COMPLETE")
    assertThat(row(payment.id)["lifecycle"]).isEqualTo("REVERSED")
    assertThat(hold(payment.id)?.get("status")).isEqualTo("CONSUMED")
    assertFunds(payment.sourceAccount, 10_000, 10_000)
  }

  @Test
  fun `RC-43 RC-44 rollback commit loss and explicit apply preserve queue and financial integrity`() {
    val payment = observed(ProviderOutcome.SUCCEEDED)
    val target = park(payment)
    val command = UUID.randomUUID()
    tx.executeWithoutResult { status ->
      assertThat(requeue(target, id = command)).isEqualTo("REQUEUED")
      status.setRollbackOnly()
    }
    assertThat(work(target)["state"]).isEqualTo("RECONCILIATION")
    assertThat(observer.queryForList("select 1 from finops_reconciliation.operator_audit where command = ?", command))
      .isEmpty()
    val lost = catchThrowable {
      tx.executeWithoutResult { check(requeue(target, id = command) == "REQUEUED") }
      error("Synthetic lost commit response")
    }
    assertThat(lost).hasMessage("Synthetic lost commit response")
    assertThat(requeue(target, id = command)).isEqualTo("REQUEUED")
    assertThat(observer.queryForList("select 1 from finops_reconciliation.recovery_release where work_id = ?", target))
      .hasSize(1)

    val separate = observed(ProviderOutcome.SUCCEEDED)
    val resolved = park(separate)
    apply(separate)
    val captured = financial.capture()
    assertThat(requeue(resolved)).isEqualTo("EFFECT_ALREADY_COMMITTED")
    assertThat(financial.capture()).isEqualTo(captured)
    assertThat(work(resolved)["attempts"]).isEqualTo(8)
  }

  private fun assertInspection(inspect: String, dispositionRole: String, target: Long) {
    withJdbc(inspect) { reader ->
      val audit = reader.queryForMap("select * from finops_reconciliation.audit_status where target = ?", target)
      assertThat(audit).containsEntry("actor", dispositionRole)
        .containsEntry("result", "ACKNOWLEDGED")
      denied { reader.execute("delete from finops_reconciliation.run") }
      denied { reader.execute("select * from finops_reconciliation.page") }
      denied {
        reader.queryForObject(
          "select finops_reconciliation.requeue(gen_random_uuid(), ?, 0, 'test', 'case', null, true, true)",
          String::class.java,
          target,
        )
      }
      denied { reader.execute("select finops_reconciliation.read_run(gen_random_uuid())") }
    }
  }

  private fun terminal(simulator: ReconciliationSimulator): PaymentIntent {
    val pin = started(simulator)
    check(submissions.record(pin, evidence(pin.payment, 2, ProviderOutcome.SUCCEEDED), budget) == "RECORDED")
    return reload(pin.payment)
  }

  private fun park(payment: PaymentIntent, reason: String = "EXHAUSTED", kind: String = "OUTCOME"): Long = checkNotNull(
    observer.queryForObject(
      """update finops.payment_recovery set state = 'RECONCILIATION', reason = ?, attempts = 8, dispatch_until = null
         where payment_id = ? and kind = ? returning id""",
      Long::class.java,
      reason,
      payment.id.value,
      kind,
    ),
  )

  private fun work(id: Long) = observer.queryForMap("select * from finops.payment_recovery where id = ?", id)

  private fun pinProof(pin: UUID): UUID = checkNotNull(
    observer.queryForObject(
      "select finops_reconciliation.attest_pin(?, null, null, null)",
      UUID::class.java,
      pin,
    ),
  )

  private fun disposition(
    target: Long,
    id: UUID = UUID.randomUUID(),
    expected: Long = 0,
    reason: String = "review",
    database: JdbcTemplate = observer,
  ): String? = database.queryForObject(
    "select finops_reconciliation.disposition(?, 'ESCALATED', 'WORK', ?, ?, ?, 'case')",
    String::class.java,
    id,
    target,
    expected,
    reason,
  )

  private fun requeue(
    target: Long,
    id: UUID = UUID.randomUUID(),
    expected: Long = 0,
    reason: String = "review",
    attestation: UUID? = null,
  ): String? = jdbc.queryForObject(
    "select finops_reconciliation.requeue(?, ?, ?, ?, 'case', ?, true, true)",
    String::class.java,
    id,
    target,
    expected,
    reason,
    attestation,
  )

  private fun withRoles(action: (Map<String, String>) -> Unit) {
    val names = listOf("inspect", "execute", "disposition", "requeue", "verifier")
    val roles = names.associateWith { "phase61_${it}_${UUID.randomUUID().toString().take(6)}" }
    roles.values.forEach { observer.execute("create role $it login password 'phase61_synthetic'") }
    try {
      val source = Path.of("scripts/grant-payment-reconciliation.sql").toFile().readLines()
        .filterNot { it.startsWith("\\set") }.joinToString("\n")
      val script = roles.entries.fold(source) { text, (name, role) -> text.replace(":\"${name}_role\"", role) }
      observer.execute(script)
      action(roles)
    } finally {
      val roleList = roles.values.joinToString(", ")
      observer.execute("drop owned by $roleList; drop role $roleList")
    }
  }

  private fun credentials(role: String) = mapOf(
    "FINOPS_RECONCILIATION_DB_URL" to checkNotNull(observerSource.url),
    "FINOPS_RECONCILIATION_DB_USER" to role,
    "FINOPS_RECONCILIATION_DB_PASSWORD" to "phase61_synthetic",
  )

  private fun <T> withJdbc(role: String, action: (JdbcTemplate) -> T): T =
    DriverManager.getConnection(observerSource.url, role, "phase61_synthetic").use {
      action(JdbcTemplate(SingleConnectionDataSource(it, true)))
    }

  private fun denied(action: () -> Unit) {
    assertThat(catchThrowable(action)?.sqlState()).isEqualTo("42501")
  }
}
