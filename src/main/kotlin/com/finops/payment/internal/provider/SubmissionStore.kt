package com.finops.payment.internal.provider

import com.finops.account.AccountOwnership
import com.finops.account.CustomerId
import com.finops.payment.PaymentId
import com.finops.payment.PaymentIntent
import com.finops.payment.PaymentObservation
import com.finops.payment.internal.PostgresPaymentRepository
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

internal data class SubmissionPin(val payment: PaymentIntent, val instance: UUID, val fence: UUID = UUID.randomUUID())

internal enum class SubmissionStage { START, ALLOCATION, EVIDENCE, DISPATCH_CLOSE }

internal class SubmissionStorageFailure(
  val stage: SubmissionStage,
  val rollbackConfirmed: Boolean,
  cause: RuntimeException,
) : RuntimeException(cause)

@Repository
internal class SubmissionStore(
  private val jdbc: JdbcTemplate,
  private val payments: PostgresPaymentRepository,
  private val manager: PlatformTransactionManager,
  private val ownership: AccountOwnership,
) {
  private val log = LoggerFactory.getLogger(javaClass)

  fun owned(id: PaymentId, actor: CustomerId): PaymentIntent? {
    val payment = payments.find(id)?.takeIf { it.initiatingCustomer == actor } ?: return null
    return payment.takeIf { ownership.ownedCurrency(it.sourceAccount, actor) != null }
  }

  fun start(pin: SubmissionPin, expectedVersion: Long, budget: Duration, window: Duration? = null): String =
    transaction(
      SubmissionStage.START,
      budget,
    ) {
      val payment = pin.payment
      val result = if (window == null) {
        jdbc.queryForObject(
          "select finops.start_payment_submission(?, ?, ?, ?, ?)",
          String::class.java,
          payment.id.value,
          payment.initiatingCustomer.value,
          expectedVersion,
          pin.instance,
          pin.fence,
        )
      } else {
        jdbc.queryForObject(
          "select finops.start_recoverable_payment(?, ?, ?, ?, ?, ?)",
          String::class.java,
          payment.id.value,
          payment.initiatingCustomer.value,
          expectedVersion,
          pin.instance,
          pin.fence,
          window.toMillis(),
        )
      }
      checkNotNull(result)
    }

  fun closeDispatch(pin: SubmissionPin, budget: Duration): Boolean = transaction(
    SubmissionStage.DISPATCH_CLOSE,
    budget,
  ) {
    checkNotNull(
      jdbc.queryForObject(
        "select finops.close_payment_dispatch(?, ?)",
        Boolean::class.java,
        pin.payment.id.value,
        pin.fence,
      ),
    )
  }

  fun closeDispatchOnExit(pin: SubmissionPin, budget: Duration) {
    val interrupted = Thread.interrupted()
    try {
      closeDispatch(pin, budget)
    } catch (_: SubmissionStorageFailure) {
      log.warn("Provider dispatch close could not be confirmed")
    } finally {
      if (interrupted) Thread.currentThread().interrupt()
    }
  }

  fun allocate(pin: SubmissionPin, prior: Long, budget: Duration): Long = transaction(
    SubmissionStage.ALLOCATION,
    budget,
  ) {
    jdbc.queryForObject(
      "select finops.allocate_payment_attempt(?, ?, ?, ?)",
      Long::class.java,
      pin.payment.id.value,
      pin.instance,
      pin.fence,
      prior,
    ) ?: 0L
  }

  fun record(pin: SubmissionPin, observation: PaymentObservation, budget: Duration): String = transaction(
    SubmissionStage.EVIDENCE,
    budget,
  ) {
    val snapshot = observation as? PaymentObservation.Snapshot
    val attempt = (observation as? PaymentObservation.Ambiguous)?.attempt
    checkNotNull(
      jdbc.queryForObject(
        "select finops.record_current_payment_observation(?, ?, ?, ?, ?, ?, ?, ?)", String::class.java,
        pin.payment.id.value, snapshot?.requestId?.value, snapshot?.intent?.beneficiaryReference,
        snapshot?.intent?.amount?.minorUnits, snapshot?.intent?.amount?.currency?.code,
        snapshot?.outcome?.name, snapshot?.revision, attempt,
      ),
    )
  }

  private fun <T : Any> transaction(stage: SubmissionStage, budget: Duration, work: () -> T): T {
    val timeoutMillis = budget.toMillis().coerceAtLeast(1)
    val transaction = TransactionTemplate(manager).apply {
      setName("payment-provider-${stage.name.lowercase()}")
      isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
      timeout = (TimeUnit.MILLISECONDS.toSeconds(timeoutMillis - 1) + 1).toInt()
    }
    var rolledBack = false
    return try {
      checkNotNull(
        transaction.execute { status ->
          check(status.isNewTransaction)
          TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCompletion(status: Int) {
              rolledBack = status == TransactionSynchronization.STATUS_ROLLED_BACK
            }
          })
          jdbc.queryForObject(
            "select set_config('statement_timeout', ?, true)",
            String::class.java,
            "${timeoutMillis}ms",
          )
          work()
        },
      )
    } catch (failure: DataAccessException) {
      throw SubmissionStorageFailure(stage, rolledBack, failure)
    } catch (failure: TransactionException) {
      throw SubmissionStorageFailure(stage, rolledBack, failure)
    }
  }
}
