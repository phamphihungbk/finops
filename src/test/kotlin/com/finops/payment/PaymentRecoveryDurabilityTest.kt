package com.finops.payment

import com.finops.payment.internal.provider.SubmissionPin
import com.finops.payment.internal.recovery.PaymentRecoveryWorker
import com.finops.payment.internal.recovery.RecoveryClaim
import com.finops.payment.internal.recovery.RecoveryReason
import com.finops.payment.internal.recovery.RecoveryStatus
import com.finops.shared.sqlState
import java.nio.file.Path
import java.sql.Statement
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener
import org.springframework.transaction.TransactionSystemException

internal class PaymentRecoveryDurabilityTest : PaymentRecoveryFixture() {
  @Autowired private lateinit var context: ApplicationContext

  @Test
  fun `PR-01 PR-05 PR-06 PR-31 start commits work while worker and dispatch eligibility are off`() {
    val pin = start(close = false)
    val payment = pin.payment
    assertThat(context.getBeansOfType(PaymentRecoveryWorker::class.java)).isEmpty()
    assertThat(work(payment)["attempts"]).isEqualTo(0)
    assertThat(row(payment.id)["ambiguous_attempt"]).isNull()
    assertFunds(payment.sourceAccount, 10_000, 2_000)
    assertThat(recovery.claim(UUID.randomUUID(), true, true, settings)).isNull()
    assertThat(submissions.closeDispatch(pin.copy(fence = UUID.randomUUID()), budget)).isFalse()
    assertThat(work(payment)["dispatch_until"]).isNotNull()
    assertThat(submissions.closeDispatch(pin, budget)).isTrue()
    assertThat(submissions.closeDispatch(pin, budget)).isFalse()
    assertThat(recovery.claim(UUID.randomUUID(), true, true, settings)?.id).isEqualTo(workId(payment))
  }

  @Test
  fun `PR-02 start and reversal producer rollback remove provisional work`() {
    val payment = reserved()
    val pin = SubmissionPin(payment, UUID.randomUUID())
    val original = row(payment.id)
    rejectCommit("payment-provider-start") {
      assertThat(catchThrowable { submissions.start(pin, payment.version, budget, budget) }).isNotNull()
    }
    assertThat(row(payment.id)).isEqualTo(original)
    assertThat(observer.queryForList("select id from finops.payment_recovery")).isEmpty()

    val settled = settled()
    val verified = confirmationFor(settled)
    tx.executeWithoutResult { status ->
      assertThat(
        jdbc.queryForObject(
          "select finops.record_payment_reversal_confirmation(?, ?, ?, ?, ?, ?)",
          String::class.java,
          settled.id.value,
          verified.reversalId,
          instance(settled),
          verified.requestId.value,
          verified.amount.minorUnits,
          verified.amount.currency.code,
        ),
      ).isEqualTo("RECORDED")
      assertThat(jdbc.queryForList("select id from finops.payment_recovery where kind = 'REVERSAL'")).hasSize(1)
      status.setRollbackOnly()
    }
    assertThat(observer.queryForList("select id from finops.payment_recovery where kind = 'REVERSAL'")).isEmpty()
    assertThat(
      observer.queryForList(
        "select * from finops.payment_reversal_confirmation where payment_id = ?",
        settled.id.value,
      ),
    )
      .isEmpty()
  }

  @Test
  fun `PR-03 PR-07 original settlement survives confirmation and abandoned dispatch becomes claimable`() {
    val settled = settled()
    val before = financial.capture()
    val verified = storedConfirmation(settled)
    assertThat(confirmation.record(settled.id, instance(settled), verified, budget)).isEqualTo("ALREADY_RECORDED")
    assertThat(work(settled, "REVERSAL")["state"]).isEqualTo("READY")
    assertThat(hold(settled.id)?.get("status")).isEqualTo("CONSUMED")
    assertThat(financial.capture()).isEqualTo(before)
    assertThat(recovery.claim(UUID.randomUUID(), true, false, settings)).isNull()

    val pin = start(close = false)
    observer.update(
      "update finops.payment_recovery set dispatch_until = clock_timestamp() where id = ?",
      workId(pin.payment),
    )
    assertThat(submissions.closeDispatch(pin, budget)).isFalse()
    assertThat(recovery.claim(UUID.randomUUID(), true, false, settings)?.id).isEqualTo(workId(pin.payment))
    assertThat(row(pin.payment.id)["provider_outcome"]).isNull()
    assertFunds(pin.payment.sourceAccount, 10_000, 2_000)
  }

  @Test
  fun `PR-08 competing instances skip the locked oldest row and break ties by ID`() {
    val payments = List(4) { start().payment }
    payments.forEach { makeDue(it) }
    independentConnection().use { lock ->
      lock.autoCommit = false
      lock.prepareStatement("select id from finops.payment_recovery where id = ? for update").use { statement ->
        statement.setLong(1, workId(payments.first()))
        statement.executeQuery().use { check(it.next()) }
      }
      val workerIds = List(2) { UUID.randomUUID() }
      val barrier = CyclicBarrier(2)
      Executors.newFixedThreadPool(2).use { pool ->
        val claims = workerIds.map { id ->
          pool.submit<Long?> {
            barrier.await(8, SECONDS)
            recovery.claim(id, true, true, settings)?.id
          }
        }
        assertThat(
          claims.map {
            it.get(8, SECONDS)
          },
        ).containsExactlyInAnyOrderElementsOf(payments.subList(1, 3).map(::workId))
      }
      lock.rollback()
      for (id in workerIds) assertThat(recovery.claim(id, true, true, settings)).isNull()
    }
    assertThat(recovery.claim(UUID.randomUUID(), true, true, settings)?.id).isEqualTo(workId(payments.first()))
    assertThat(recovery.claim(UUID.randomUUID(), true, true, settings)?.id).isEqualTo(workId(payments.last()))
  }

  @Test
  fun `PR-09 PR-11 PR-24 PR-26 claim loss never authorizes I O and durable timing survives takeover`() {
    val payment = start().payment
    val never = RecoveryStatus { _, _, _, _ -> error("Unconfirmed claim called HTTP") }
    val first = worker(never)
    rejectCommit("payment-recovery-claim") { first.poll() }
    assertThat(work(payment)["attempts"]).isEqualTo(0)
    val before = databaseNow()
    listen(object : TransactionExecutionListener {
      override fun afterCommit(transaction: TransactionExecution, failure: Throwable?) {
        if (transaction.transactionName == "payment-recovery-claim") {
          throw TransactionSystemException("Synthetic lost claim response")
        }
      }
    }) { first.poll() }
    val due = dueTime(payment)
    val old = work(payment)["claim_token"]
    assertThat(old).isNotNull()
    assertThat(work(payment)["attempts"]).isEqualTo(1)
    assertThat(due).isAfter(before.plusSeconds(3)).isBefore(databaseNow().plusSeconds(7))
    val alternative = settings.copy(initialDelay = Duration.ofMillis(20))
    val replacement = UUID.randomUUID()
    makeDue(payment)
    assertThat(recovery.claim(replacement, true, true, alternative)).isNull()
    observer.update("update finops.payment_recovery set next_eligible_at = ? where id = ?", due, workId(payment))
    expire(payment)
    assertThat(recovery.claim(replacement, true, true, alternative)).isNull()
    assertThat(dueTime(payment)).isEqualTo(due)
    makeDue(payment)
    val next = checkNotNull(recovery.claim(replacement, true, true, alternative))
    assertThat(next.token).isNotEqualTo(old)
    assertThat(work(payment)["attempts"]).isEqualTo(2)
    assertThat(work(payment)["id"]).isEqualTo(next.id)
  }

  @Test
  fun `PR-10 expiry and replacement reject every stale write`() {
    val payment = start().payment
    val original = checkNotNull(recovery.claim(UUID.randomUUID(), true, true, settings))
    expire(payment)
    fun verify() {
      val before = row(payment.id)
      val schedule = work(payment)
      val operations = listOf<() -> String?>(
        { recovery.record(original, evidence(payment, 1, ProviderOutcome.SUCCEEDED), budget) },
        { recovery.apply(original, budget) },
        { recovery.finish(original, null, 8, budget) },
        { recovery.finish(original, RecoveryReason.PENDING, 8, budget) },
        { recovery.finish(original, RecoveryReason.PIN_MISMATCH, 8, budget) },
      )
      operations.forEach { operation -> assertThat(catchThrowable { operation() }?.sqlState()).isEqualTo("55000") }
      assertThat(row(payment.id)).isEqualTo(before)
      assertThat(work(payment)).isEqualTo(schedule)
    }
    verify()
    makeDue(payment)
    assertThat(recovery.claim(UUID.randomUUID(), true, true, settings)?.token).isNotEqualTo(original.token)
    verify()
  }

  @Test
  fun `PR-25 PR-29 exhausted attempts become durable reconciliation unless the effect committed`() {
    val one = settings.copy(maxAttempts = 1)
    val abandoned = start().payment
    checkNotNull(recovery.claim(UUID.randomUUID(), true, true, one))
    expire(abandoned)
    makeDue(abandoned)
    assertThat(recovery.claim(UUID.randomUUID(), true, true, one)).isNull()
    assertThat(work(abandoned)).containsEntry("state", "RECONCILIATION").containsEntry("reason", "EXHAUSTED")

    val reported = start().payment
    val last = checkNotNull(recovery.claim(UUID.randomUUID(), true, true, one))
    assertThat(recovery.finish(last, RecoveryReason.NOT_EXECUTED, 1, budget)).isEqualTo("RECONCILIATION")
    assertThat(work(reported)).containsEntry("attempts", 1).containsEntry("reason", "EXHAUSTED")
    assertThat(work(reported)["last_checked_at"]).isNotNull()

    val completed = terminal(ProviderOutcome.SUCCEEDED)
    checkNotNull(recovery.claim(UUID.randomUUID(), false, true, one))
    apply(completed)
    expire(completed)
    makeDue(completed)
    assertThat(recovery.claim(UUID.randomUUID(), false, false, one)).isNull()
    assertThat(work(completed)).containsEntry("state", "COMPLETE").containsEntry("reason", null)
    worker(RecoveryStatus { _, _, _, _ -> error("Quarantined payment reached HTTP") }, config = one).poll()
    assertThat(work(abandoned)["attempts"]).isEqualTo(1)
    assertFunds(reported.sourceAccount, 10_000, 2_000)
  }

  @Test
  fun `PR-30 database roles deny bypass and diagnostics reveal only bounded operational data`() {
    start()
    val seed = checkNotNull(recovery.claim(UUID.randomUUID(), true, false, settings))
    recovery.finish(seed, RecoveryReason.PIN_MISMATCH, 8, budget)
    independentConnection().use { connection ->
      connection.createStatement().use { sql ->
        sql.execute("create role phase55_runtime; create role phase55_diagnostics")
        try {
          installGrants(sql)
          assertRuntimeCannotBypass(sql, seed)
          assertRestrictedDiagnostics(sql)
        } finally {
          sql.execute("reset role; drop owned by phase55_runtime, phase55_diagnostics")
          sql.execute("drop role phase55_runtime, phase55_diagnostics")
        }
      }
    }
  }

  private fun installGrants(sql: Statement) {
    val scripts = listOf(
      "payment-runtime" to "runtime",
      "payment-recovery-runtime" to "runtime",
      "payment-recovery-diagnostics" to "diagnostics",
    )
    for ((file, name) in scripts) {
      val variable = "${name}_role"
      val script = Path.of("scripts/grant-$file.sql").toFile().readLines()
        .filterNot { it.startsWith("\\set") }.joinToString("\n")
        .replace(":\"$variable\"", "phase55_$name")
      sql.execute(script)
    }
  }

  private fun assertRuntimeCannotBypass(sql: Statement, seed: RecoveryClaim) {
    sql.execute("set role phase55_runtime")
    assertThat(catchThrowable { sql.execute("update finops.payment_recovery set state = 'READY'") }?.sqlState())
      .isEqualTo("42501")
    assertThat(catchThrowable { sql.execute("select finops.seed_payment_recovery()") }?.sqlState()).isEqualTo("42501")
    val stale = "select finops.finish_payment_recovery(${seed.id}, '${seed.token}', 'PENDING', 8)"
    assertThat(catchThrowable { sql.execute(stale) }?.sqlState()).isEqualTo("55000")
  }

  private fun assertRestrictedDiagnostics(sql: Statement) {
    sql.execute("set role phase55_diagnostics")
    sql.executeQuery("select * from finops.payment_recovery_diagnostics").use { rows ->
      check(rows.next())
      assertThat(rows.getString("reason")).isEqualTo("PIN_MISMATCH")
      assertThat((1..rows.metaData.columnCount).map(rows.metaData::getColumnName)).containsExactly(
        "id", "payment_id", "kind", "state", "attempts", "next_eligible_at", "last_checked_at", "reason", "journal_id",
      )
    }
    assertThat(catchThrowable { sql.execute("delete from finops.payment_recovery_diagnostics") }?.sqlState())
      .isIn("42501", "55000")
    for (table in listOf("payment_recovery", "payment", "ledger_hold")) {
      assertThat(catchThrowable { sql.execute("delete from finops.$table") }?.sqlState()).isEqualTo("42501")
    }
  }

  private fun rejectCommit(name: String, action: () -> Unit) {
    listen(
      object : TransactionExecutionListener {
        override fun beforeCommit(transaction: TransactionExecution) {
          if (transaction.transactionName == name) jdbc.execute("select 1/0")
        }
      },
      action,
    )
  }
}
