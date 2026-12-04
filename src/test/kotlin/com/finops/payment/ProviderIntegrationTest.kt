package com.finops.payment

import com.finops.account.CustomerId
import com.finops.account.internal.AccountAction
import com.finops.ledger.ReservationResult
import com.finops.payment.internal.provider.HttpFailure
import com.finops.payment.internal.provider.PaymentSubmissionService
import com.finops.payment.internal.provider.ProviderSettings
import com.finops.payment.internal.provider.SimulatorHttpClient
import com.finops.payment.internal.provider.SimulatorReply
import com.finops.payment.internal.provider.SubmissionResult
import com.finops.payment.internal.provider.SubmissionStage
import com.finops.payment.internal.provider.SubmissionStore
import java.net.URI
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener

internal class ProviderIntegrationTest : BalanceReservationFixture() {
  @Autowired private lateinit var store: SubmissionStore

  @Test
  fun `PI-03 PI-05 PI-09 PI-11 PI-21 committed attempts precede HTTP and one start wins`() {
    val payment = reserved()
    val other = reserved()
    SimulatorProcess(payment.providerRequestId.value).use { simulator ->
      val config = settings(simulator.url, 3)
      val client = SimulatorHttpClient(config, FIXTURE_CREDENTIAL)
      val service = PaymentSubmissionService(config, client, store)
      val competitor = PaymentSubmissionService(config, client, store)
      Executors.newSingleThreadExecutor().use { worker ->
        val result = worker.submit<SubmissionResult> { service.submit(actor, payment.id, payment.version) }
        completeThreeAttempts(payment, simulator) { verifySaturationAndDuplicate(service, competitor, payment, other) }
        assertThat((result.get(8, SECONDS) as SubmissionResult.Confirmed).snapshot.outcome)
          .isEqualTo(ProviderOutcome.SUCCEEDED)
      }
      assertThat(row(payment.id)).containsEntry("ambiguous_attempt", 2L)
      assertThat(hold(payment.id)).containsEntry("status", "ACTIVE")
      assertThat(simulator.receivedNothing()).isTrue()
    }
  }

  @Test
  fun `PI-04 PI-06 PI-07 discovery failure and failed eligibility leave a cancellable reservation`() {
    val payment = reserved()
    SimulatorProcess(payment.providerRequestId.value, normal = true).use { simulator ->
      val badCredential = service(simulator, credential = "wrong-token")
      assertThat(badCredential.submit(actor, payment.id, payment.version))
        .isEqualTo(SubmissionResult.ProviderFailure(HttpFailure.AUTHENTICATION, null))
      val valid = service(simulator)
      assertThat(valid.submit(CustomerId(UUID.randomUUID()), payment.id, 0))
        .isEqualTo(SubmissionResult.Rejection.SOURCE_UNAVAILABLE)
      assertThat(valid.submit(actor, payment.id, 0)).isEqualTo(SubmissionResult.Rejection.STALE_VERSION)
      accounts.transition(payment.sourceAccount, AccountAction.BLOCK)
      assertThat(
        valid.submit(actor, payment.id, payment.version),
      ).isEqualTo(SubmissionResult.Rejection.SOURCE_INELIGIBLE)
      assertThat(row(payment.id)).containsEntry("lifecycle", "RESERVED").containsEntry("submission_attempt", 0L)
      assertThat(
        payments.cancel(actor, payment.id, payment.version),
      ).isInstanceOf(ReservationResult.Cancelled::class.java)
      assertThat(
        valid.submit(actor, payment.id, payment.version),
      ).isEqualTo(SubmissionResult.Rejection.ILLEGAL_TRANSITION)
    }
  }

  @Test
  fun `PI-08 PI-24 PI-32 a committed start defeats cancellation and pending ends dispatch`() {
    val payment = reserved()
    val snapshot = financial.capture()
    SimulatorProcess(payment.providerRequestId.value, normal = true).use { simulator ->
      val result = service(simulator).submit(actor, payment.id, payment.version) as SubmissionResult.Confirmed
      assertThat(result.snapshot.outcome).isEqualTo(ProviderOutcome.PENDING)
      accounts.transition(payment.sourceAccount, AccountAction.BLOCK)
      assertThat(payments.cancel(actor, payment.id, 3)).isEqualTo(ReservationResult.Rejection.ILLEGAL_TRANSITION)
      assertThat(
        row(payment.id),
      ).containsEntry("submission_attempt", 1L).containsEntry("lifecycle", "SUBMISSION_STARTED")
      assertThat(hold(payment.id)).containsEntry("status", "ACTIVE")
      assertThat(financial.capture()).isEqualTo(snapshot)
    }
  }

  @Test
  fun `PI-10 PI-12 start response lost after commit does not send and repeated start cannot recover`() {
    val payment = reserved()
    SimulatorProcess(payment.providerRequestId.value).use { simulator ->
      val service = service(simulator)
      failCommitResponse("start") {
        assertThat(service.submit(actor, payment.id, payment.version))
          .isEqualTo(SubmissionResult.StorageFailure(SubmissionStage.START, false))
      }
      assertThat(row(payment.id)).containsEntry("submission_attempt", 1L)
      assertThat(service(simulator).submit(actor, payment.id, payment.version))
        .isEqualTo(SubmissionResult.Rejection.ALREADY_STARTED)
      assertThat(simulator.receivedNothing()).isTrue()
    }
  }

  @Test
  fun `PI-11 committed but uncertain retry allocation does not authorize another send`() {
    val payment = reserved()
    SimulatorProcess(payment.providerRequestId.value).use { simulator ->
      Executors.newSingleThreadExecutor().use { worker ->
        failCommitResponse("allocation") {
          val pending = worker.submit<SubmissionResult> {
            service(simulator, 3).submit(actor, payment.id, payment.version)
          }
          simulator.awaitSubmit(payment.providerRequestId.value)
          simulator.continueSubmit()
          assertThat(
            pending.get(8, SECONDS),
          ).isEqualTo(SubmissionResult.StorageFailure(SubmissionStage.ALLOCATION, false))
        }
      }
      assertThat(row(payment.id)).containsEntry("submission_attempt", 2L).containsEntry("ambiguous_attempt", 1L)
      assertThat(simulator.receivedNothing()).isTrue()
    }
  }

  @Test
  fun `PI-17 replacement after start commit cannot accept the first allocated send`() {
    val payment = reserved()
    var replacement: SimulatorProcess? = null
    val previous = manager.transactionExecutionListeners.toList()
    SimulatorProcess(payment.providerRequestId.value).use { original ->
      manager.setTransactionExecutionListeners(
        previous + object : TransactionExecutionListener {
          override fun afterCommit(transaction: TransactionExecution, failure: Throwable?) {
            if (transaction.transactionName != "payment-provider-start") return
            original.close()
            replacement = SimulatorProcess(payment.providerRequestId.value, original.port)
          }
        },
      )
      try {
        assertThat(service(original).submit(actor, payment.id, payment.version))
          .isEqualTo(SubmissionResult.ProviderFailure(HttpFailure.INSTANCE_MISMATCH, 1))
        assertThat(checkNotNull(replacement).receivedNothing()).isTrue()
        assertThat(row(payment.id)).containsEntry("simulator_instance_id", original.instance)
        assertThat(hold(payment.id)).containsEntry("status", "ACTIVE")
      } finally {
        manager.setTransactionExecutionListeners(previous)
        replacement?.close()
      }
    }
  }

  @Test
  fun `PI-18 PI-19 pinned status distinguishes timeout windows and a replacement rejects retries`() {
    val payment = reserved()
    val original = SimulatorProcess(payment.providerRequestId.value)
    original.use { simulator ->
      val config = settings(
        simulator.url,
        3,
      ).copy(minBackoff = Duration.ofMillis(800), maxBackoff = Duration.ofMillis(800))
      val client = SimulatorHttpClient(config, FIXTURE_CREDENTIAL)
      val service = PaymentSubmissionService(config, client, store)
      Executors.newSingleThreadExecutor().use { worker ->
        val pending = worker.submit<SubmissionResult> { service.submit(actor, payment.id, payment.version) }
        simulator.awaitSubmit(payment.providerRequestId.value)
        simulator.continueSubmit()
        val instance = checkNotNull(simulator.instance)
        assertThat(client.status(instance, payment.providerRequestId, payment.intent, Duration.ofSeconds(2)))
          .isEqualTo(SimulatorReply.Received(null))
        simulator.awaitSubmit(payment.providerRequestId.value)
        simulator.continueSubmit()
        val status = client.status(instance, payment.providerRequestId, payment.intent, Duration.ofSeconds(2))
        assertThat((status as SimulatorReply.Received).value?.outcome).isEqualTo(ProviderOutcome.SUCCEEDED)
        simulator.close()
        SimulatorProcess(payment.providerRequestId.value, simulator.port).use { replacement ->
          assertThat(pending.get(8, SECONDS))
            .isEqualTo(SubmissionResult.ProviderFailure(HttpFailure.INSTANCE_MISMATCH, 3))
          assertThat(replacement.receivedNothing()).isTrue()
        }
      }
      assertThat(row(payment.id)).containsEntry("ambiguous_attempt", 2L)
      assertThat(hold(payment.id)).containsEntry("status", "ACTIVE")
    }
  }

  @Test
  fun `PI-25 PI-26 cancellation after allocation distinguishes unsent from in-flight ambiguity`() {
    verifyCancellation(afterHandoff = false)
    verifyCancellation(afterHandoff = true)
  }

  private fun verifyCancellation(afterHandoff: Boolean) {
    val payment = reserved()
    SimulatorProcess(payment.providerRequestId.value).use { simulator ->
      val result = java.util.concurrent.CompletableFuture<SubmissionResult>()
      val thread = Thread.ofPlatform().unstarted {
        result.complete(service(simulator, 3).submit(actor, payment.id, 1))
      }
      val listeners = manager.transactionExecutionListeners.toList()
      manager.setTransactionExecutionListeners(
        listeners + object : TransactionExecutionListener {
          override fun afterCommit(transaction: TransactionExecution, failure: Throwable?) {
            if (!afterHandoff && transaction.transactionName == "payment-provider-start") thread.interrupt()
          }
        },
      )
      try {
        thread.start()
        if (afterHandoff) {
          simulator.awaitSubmit(payment.providerRequestId.value)
          thread.interrupt()
          simulator.continueSubmit()
          assertThat(result.get(8, SECONDS)).isEqualTo(SubmissionResult.ProviderFailure(HttpFailure.CANCELLED, 1))
          assertThat(row(payment.id)).containsEntry("ambiguous_attempt", 1L)
        } else {
          assertThat(result.get(8, SECONDS)).isEqualTo(SubmissionResult.Unsent(1, true))
          assertThat(row(payment.id)["ambiguous_attempt"]).isNull()
        }
        assertThat(hold(payment.id)).containsEntry("status", "ACTIVE")
        assertThat(simulator.receivedNothing()).isTrue()
      } finally {
        thread.interrupt()
        thread.join(2000)
        manager.setTransactionExecutionListeners(listeners)
      }
    }
  }

  @Test
  fun `PI-31 failed evidence commit after a retryable failure stops further attempts`() {
    val payment = reserved()
    SimulatorProcess(payment.providerRequestId.value).use { simulator ->
      failCommitResponse("evidence") {
        Executors.newSingleThreadExecutor().use { worker ->
          val pending = worker.submit<SubmissionResult> {
            service(simulator, 3).submit(actor, payment.id, payment.version)
          }
          simulator.awaitSubmit(payment.providerRequestId.value)
          simulator.continueSubmit()
          assertThat(
            pending.get(8, SECONDS),
          ).isEqualTo(SubmissionResult.StorageFailure(SubmissionStage.EVIDENCE, false))
        }
      }
      assertThat(row(payment.id)).containsEntry("submission_attempt", 1L)
      assertThat(simulator.receivedNothing()).isTrue()
    }
  }

  private fun completeThreeAttempts(payment: PaymentIntent, simulator: SimulatorProcess, afterFirst: () -> Unit) {
    for (attempt in 1L..3L) {
      simulator.awaitSubmit(payment.providerRequestId.value)
      assertCommitted(payment, simulator, attempt)
      if (attempt == 1L) afterFirst()
      simulator.continueSubmit()
    }
  }

  private fun verifySaturationAndDuplicate(
    service: PaymentSubmissionService,
    competitor: PaymentSubmissionService,
    payment: PaymentIntent,
    other: PaymentIntent,
  ) {
    assertThat(service.submit(actor, other.id, other.version)).isEqualTo(SubmissionResult.Rejection.CAPACITY)
    assertThat(row(other.id)).containsEntry("submission_attempt", 0L)
    assertThat(competitor.submit(actor, payment.id, 0)).isEqualTo(SubmissionResult.Rejection.ALREADY_STARTED)
  }

  private fun reserved(): PaymentIntent {
    val payment = created(funded(1000))
    check(payments.reserve(actor, payment.id, payment.version) is ReservationResult.Reserved)
    return checkNotNull(repository.find(payment.id))
  }

  private fun settings(url: URI, attempts: Int = 1) = ProviderSettings(
    url,
    maxConcurrent = 1,
    overall = Duration.ofSeconds(7),
    attempt = Duration.ofSeconds(4),
    maxAttempts = attempts,
  )

  private fun service(simulator: SimulatorProcess, attempts: Int = 1, credential: String = FIXTURE_CREDENTIAL) =
    settings(simulator.url, attempts).let { PaymentSubmissionService(it, SimulatorHttpClient(it, credential), store) }

  private fun assertCommitted(payment: PaymentIntent, simulator: SimulatorProcess, attempt: Long) {
    assertThat(row(payment.id)).containsEntry("submission_attempt", attempt)
      .containsEntry("simulator_instance_id", simulator.instance)
    independentConnection().use { c ->
      c.autoCommit = false
      val independent = JdbcTemplate(SingleConnectionDataSource(c, true))
      independent.queryForObject(
        "select id from finops.account where id = ? for update nowait",
        UUID::class.java,
        payment.sourceAccount.value,
      )
      independent.queryForObject(
        "select id from finops.payment where id = ? for update nowait",
        UUID::class.java,
        payment.id.value,
      )
      independent.queryForObject(
        "select ledger_account_id from finops.ledger_account_balance where ledger_account_id = ? for update nowait",
        UUID::class.java,
        liability(payment.sourceAccount),
      )
      c.rollback()
    }
  }

  private fun failCommitResponse(stage: String, action: () -> Unit) {
    val prior = manager.transactionExecutionListeners.toList()
    manager.setTransactionExecutionListeners(
      prior + object : TransactionExecutionListener {
        override fun afterCommit(transaction: TransactionExecution, failure: Throwable?) {
          if (transaction.transactionName == "payment-provider-$stage") {
            throw org.springframework.transaction.TransactionSystemException("Synthetic lost transaction response")
          }
        }
      },
    )
    try {
      action()
    } finally {
      manager.setTransactionExecutionListeners(prior)
    }
  }
}
