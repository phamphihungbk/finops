package com.finops.payment

import com.finops.payment.internal.PaymentTransition
import com.finops.payment.internal.provider.PaymentSubmissionService
import com.finops.payment.internal.provider.ProviderSettings
import com.finops.payment.internal.provider.SimulatorHttpClient
import com.finops.payment.internal.provider.SubmissionResult
import com.finops.payment.internal.recovery.RecoveryStatus
import java.sql.Connection
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener

internal class PaymentRecoveryWorkerTest : PaymentRecoveryFixture() {
  @Test
  fun `PR-06 PR-13 lost terminal HTTP responses recover separately committed evidence and apply once`() {
    for ((script, outcome) in listOf("AFTER" to ProviderOutcome.SUCCEEDED, "REJECTED" to ProviderOutcome.REJECTED)) {
      val payment = reserved()
      withSimulator(payment, script) { process, client, provider ->
        assertThat(PaymentSubmissionService(provider, client, submissions).submit(actor, payment.id, payment.version))
          .isInstanceOf(SubmissionResult.ProviderFailure::class.java)
        process.awaitSubmit(payment.providerRequestId.value)
        assertThat(work(payment)["dispatch_until"]).isNull()
        assertThat(row(payment.id)["provider_outcome"]).isNull()
        assertThat(row(payment.id)["ambiguous_attempt"]).isEqualTo(1L)
        val processor = worker(RecoveryStatus(client::status))
        listen(object : TransactionExecutionListener {
          override fun beforeBegin(transaction: TransactionExecution) {
            if (transaction.transactionName != "payment-recovery-apply") return
            assertThat(row(payment.id)["provider_outcome"]).isEqualTo(outcome.name)
            assertThat(row(payment.id)["lifecycle"]).isEqualTo("SUBMISSION_STARTED")
            assertThat(hold(payment.id)?.get("status")).isEqualTo("ACTIVE")
          }
        }) { processor.poll() }
        process.awaitStatus(payment.providerRequestId.value)
        assertThat(work(payment)["state"]).isEqualTo("COMPLETE")
        val expectedFunds = if (outcome == ProviderOutcome.SUCCEEDED) 2_000L else 10_000L
        assertFunds(payment.sourceAccount, expectedFunds, expectedFunds)
        val committed = financial.capture()
        processor.poll()
        assertThat(financial.capture()).isEqualTo(committed)
        assertThat(process.receivedNothing()).isTrue()
      }
    }
  }

  @Test
  fun `PR-14 PR-23 timeout before execution and pending keep funds reserved with no resubmission`() {
    for ((script, reason) in listOf("BEFORE" to "NOT_EXECUTED", "PENDING" to "PENDING")) {
      val payment = reserved()
      withSimulator(payment, script) { process, client, provider ->
        assertThat(PaymentSubmissionService(provider, client, submissions).submit(actor, payment.id, payment.version))
          .isInstanceOf(SubmissionResult.ProviderFailure::class.java)
        process.awaitSubmit(payment.providerRequestId.value)
        val processor = worker(RecoveryStatus(client::status))
        processor.poll()
        process.awaitStatus(payment.providerRequestId.value)
        assertThat(work(payment)).containsEntry("state", "READY").containsEntry("reason", reason)
        assertThat(dueTime(payment)).isAfter(databaseNow())
        processor.poll()
        assertThat(work(payment)["attempts"]).isEqualTo(1)
        assertThat(process.receivedNothing()).isTrue()
        assertThat(row(payment.id)["simulator_instance_id"]).isEqualTo(process.instance)
        assertFunds(payment.sourceAccount, 10_000, 2_000)
      }
    }
  }

  @Test
  fun `PR-15 PR-16 a real HTTP barrier allows newer committed evidence and guards version and amount`() {
    val payment = reserved()
    withSimulator(payment, "BARRIER_PENDING") { process, client, _ ->
      val pin = start(payment, checkNotNull(process.instance))
      client.submit(pin.instance, payment.providerRequestId, payment.intent, budget)
      process.awaitSubmit(payment.providerRequestId.value)
      whileStatusBlocked(process, payment, RecoveryStatus(client::status)) {
        val placed = reload(payment)
        assertThat(transitions.record(payment.id, placed.version, evidence(payment, 2, ProviderOutcome.SUCCEEDED)))
          .isEqualTo(PaymentTransition.Recorded)
        assertThat(hold(payment.id)?.get("status")).isEqualTo("ACTIVE")
      }
      assertThat(work(payment)["state"]).isEqualTo("COMPLETE")
      assertThat(row(payment.id)).containsEntry("provider_revision", 2L).containsEntry("provider_outcome", "SUCCEEDED")
      assertFunds(payment.sourceAccount, 2_000, 2_000)
      assertThat(process.receivedNothing()).isTrue()
    }

    val withVersionChange = reserved()
    withSimulator(withVersionChange, "BARRIER_SUCCESS") { process, client, _ ->
      val pin = start(withVersionChange, checkNotNull(process.instance))
      client.submit(pin.instance, withVersionChange.providerRequestId, withVersionChange.intent, budget)
      process.awaitSubmit(withVersionChange.providerRequestId.value)
      whileStatusBlocked(process, withVersionChange, RecoveryStatus(client::status)) {
        assertThat(submissions.record(pin, PaymentObservation.Ambiguous(1), budget)).isEqualTo("RECORDED")
      }
      assertThat(row(withVersionChange.id)["lifecycle"]).isEqualTo("SETTLED")
      assertThat(row(withVersionChange.id)["ambiguous_attempt"]).isEqualTo(1L)
    }
  }

  @Test
  fun `PR-10 a terminal HTTP reply received at lease expiry cannot record evidence or move funds`() {
    val payment = reserved()
    withSimulator(payment, "BARRIER_SUCCESS") { process, client, _ ->
      val pin = start(payment, checkNotNull(process.instance))
      client.submit(pin.instance, payment.providerRequestId, payment.intent, budget)
      process.awaitSubmit(payment.providerRequestId.value)
      whileStatusBlocked(process, payment, RecoveryStatus(client::status)) { expire(payment) }
      assertThat(row(payment.id)["provider_outcome"]).isNull()
      assertThat(work(payment)["state"]).isEqualTo("READY")
      assertFunds(payment.sourceAccount, 10_000, 2_000)
    }
  }

  @Test
  fun `PR-23 PR-27 a gateway loss keeps backoff and an authenticated pin mismatch hands off permanently`() {
    val gateway = reserved()
    SimulatorProcess(gateway.providerRequestId.value, faults = "503").use { process ->
      start(gateway, checkNotNull(process.instance))
      val client = SimulatorHttpClient(ProviderSettings(process.url), FIXTURE_CREDENTIAL)
      worker(RecoveryStatus(client::status)).poll()
      process.awaitStatus(gateway.providerRequestId.value)
      assertThat(work(gateway)).containsEntry("reason", "STATUS_UNAVAILABLE").containsEntry("attempts", 1)
      assertThat(dueTime(gateway)).isAfter(databaseNow())
      assertFunds(gateway.sourceAccount, 10_000, 2_000)
    }
    val payment = reserved()
    withSimulator(payment, "BEFORE") { process, client, _ ->
      start(payment, UUID.randomUUID())
      worker(RecoveryStatus(client::status)).poll()
      assertThat(work(payment)).containsEntry("state", "RECONCILIATION").containsEntry("reason", "PIN_MISMATCH")
      assertThat(work(payment)["last_checked_at"]).isNotNull()
      worker(RecoveryStatus(client::status)).poll()
      assertThat(process.receivedNothing()).isTrue()
      assertFunds(payment.sourceAccount, 10_000, 2_000)
    }
  }

  @Test
  fun `PR-23 a gateway failure still yields to terminal evidence committed during lookup`() {
    val payment = reserved()
    SimulatorProcess(payment.providerRequestId.value, faults = "barrier-503").use { process ->
      val pin = start(payment, checkNotNull(process.instance))
      val provider = ProviderSettings(process.url, attempt = budget)
      val client = SimulatorHttpClient(provider, FIXTURE_CREDENTIAL)
      whileStatusBlocked(process, payment, RecoveryStatus(client::status)) {
        assertThat(submissions.record(pin, evidence(payment, 1, ProviderOutcome.SUCCEEDED), budget))
          .isEqualTo("RECORDED")
      }
      assertThat(work(payment)["state"]).isEqualTo("COMPLETE")
      assertFunds(payment.sourceAccount, 2_000, 2_000)
    }
  }

  @Test
  fun `PR-28 mismatched intent and contradictory evidence keep the confirmed payment facts`() {
    val mismatch = reserved()
    SimulatorProcess(mismatch.providerRequestId.value, faults = "mismatch").use { process ->
      start(mismatch, checkNotNull(process.instance))
      val client = SimulatorHttpClient(ProviderSettings(process.url), FIXTURE_CREDENTIAL)
      worker(RecoveryStatus(client::status)).poll()
      process.awaitStatus(mismatch.providerRequestId.value)
      assertThat(work(mismatch)).containsEntry("reason", "EVIDENCE_CONFLICT").containsEntry("state", "RECONCILIATION")
      assertThat(row(mismatch.id)["provider_outcome"]).isNull()
      assertFunds(mismatch.sourceAccount, 10_000, 2_000)
    }
    val payment = reserved()
    withSimulator(payment, "BARRIER_SUCCESS") { process, client, _ ->
      val pin = start(payment, checkNotNull(process.instance))
      client.submit(pin.instance, payment.providerRequestId, payment.intent, budget)
      process.awaitSubmit(payment.providerRequestId.value)
      whileStatusBlocked(process, payment, RecoveryStatus(client::status)) {
        val placed = reload(payment)
        assertThat(transitions.record(payment.id, placed.version, evidence(payment, 1, ProviderOutcome.REJECTED)))
          .isEqualTo(PaymentTransition.Recorded)
      }
      assertThat(work(payment)).containsEntry("reason", "EVIDENCE_CONFLICT").containsEntry("state", "RECONCILIATION")
      assertThat(row(payment.id)["provider_outcome"]).isEqualTo("REJECTED")
      assertFunds(payment.sourceAccount, 10_000, 2_000)
    }
  }

  private fun whileStatusBlocked(
    process: SimulatorProcess,
    payment: PaymentIntent,
    status: RecoveryStatus,
    change: () -> Unit,
  ) {
    Executors.newSingleThreadExecutor().use { pool ->
      val pending = pool.submit { worker(status).poll() }
      try {
        process.awaitStatus(payment.providerRequestId.value)
        assertFinancialRowsUnlocked(payment)
        change()
      } finally {
        process.continueStatus()
      }
      pending.get(10, SECONDS)
    }
  }

  private fun assertFinancialRowsUnlocked(payment: PaymentIntent) {
    independentConnection().use { database ->
      database.autoCommit = false
      database.createStatement().use { it.execute("set local lock_timeout = '500ms'") }
      val locks = listOf(
        "select id from finops.account where id = ? for update" to payment.sourceAccount.value,
        "select ledger_account_id from finops.ledger_account_balance where ledger_account_id = ? for update" to
          liability(payment.sourceAccount),
        "select id from finops.payment where id = ? for update" to payment.id.value,
      )
      locks.forEach { (query, id) -> assertRowUnlocked(database, query, id) }
      database.rollback()
    }
  }

  private fun assertRowUnlocked(database: Connection, query: String, id: UUID) {
    database.prepareStatement(query).use { statement ->
      statement.setObject(1, id)
      statement.executeQuery().use { assertThat(it.next()).isTrue() }
    }
  }

  private fun withSimulator(
    payment: PaymentIntent,
    script: String,
    action: (SimulatorProcess, SimulatorHttpClient, ProviderSettings) -> Unit,
  ) {
    SimulatorProcess(payment.providerRequestId.value, recoveryScript = script).use { process ->
      val provider = ProviderSettings(
        process.url,
        overall = Duration.ofSeconds(7),
        attempt = budget,
        maxAttempts = 1,
      )
      action(process, SimulatorHttpClient(provider, FIXTURE_CREDENTIAL), provider)
    }
  }
}
