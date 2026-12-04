package com.finops.payment.internal.provider

import com.finops.account.CustomerId
import com.finops.payment.PaymentId
import com.finops.payment.PaymentLifecycle
import com.finops.payment.PaymentObservation
import java.time.Duration
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionSynchronizationManager

internal sealed interface SubmissionResult {
  data class Confirmed(val snapshot: PaymentObservation.Snapshot) : SubmissionResult
  data class ProviderFailure(val failure: HttpFailure, val attempt: Long?) : SubmissionResult
  data class Unsent(val attempt: Long?, val cancelled: Boolean) : SubmissionResult
  data class StorageFailure(val stage: SubmissionStage, val rollbackConfirmed: Boolean) : SubmissionResult
  data class EvidenceRejected(val reason: String) : SubmissionResult

  enum class Rejection : SubmissionResult {
    CAPACITY,
    SOURCE_UNAVAILABLE,
    SOURCE_INELIGIBLE,
    ILLEGAL_TRANSITION,
    STALE_VERSION,
    ALREADY_STARTED,
    HOLD_UNAVAILABLE,
    INVALID_INPUT,
    ATTEMPT_NOT_AUTHORIZED,
  }
}

@Service
@ConditionalOnProperty(prefix = "finops.payment.provider", name = ["enabled"], havingValue = "true")
internal class PaymentSubmissionService(
  private val settings: ProviderSettings,
  private val client: SimulatorHttpClient,
  private val store: SubmissionStore,
) {
  private val permits = Semaphore(settings.maxConcurrent)
  private val log = LoggerFactory.getLogger(javaClass)

  fun submit(actor: CustomerId, id: PaymentId, expectedVersion: Long): SubmissionResult {
    check(
      !TransactionSynchronizationManager.isActualTransactionActive() &&
        TransactionSynchronizationManager.getResourceMap().isEmpty(),
    ) {
      "Provider submission requires no ambient transaction"
    }
    if (!permits.tryAcquire()) return SubmissionResult.Rejection.CAPACITY.also { log.info("Provider capacity reached") }
    val deadline = System.nanoTime() + settings.overall.toNanos()
    return try {
      dispatch(actor, id, expectedVersion, deadline)
    } catch (failure: SubmissionStorageFailure) {
      log.warn("Provider storage failed at {}", failure.stage)
      SubmissionResult.StorageFailure(failure.stage, failure.rollbackConfirmed)
    } finally {
      permits.release()
    }
  }

  private fun dispatch(actor: CustomerId, id: PaymentId, version: Long, deadline: Long): SubmissionResult {
    val payment = store.owned(id, actor)
    return when (payment?.lifecycle) {
      null -> SubmissionResult.Rejection.SOURCE_UNAVAILABLE
      PaymentLifecycle.SUBMISSION_STARTED -> SubmissionResult.Rejection.ALREADY_STARTED
      PaymentLifecycle.RESERVED -> discoverAndStart(payment, version, deadline)
      else -> SubmissionResult.Rejection.ILLEGAL_TRANSITION
    }
  }

  private fun discoverAndStart(
    payment: com.finops.payment.PaymentIntent,
    version: Long,
    deadline: Long,
  ): SubmissionResult {
    val discoveryBudget = remaining(deadline) ?: return unsent(null)
    val discovery = client.identity(discoveryBudget.coerceAtMost(settings.attempt))
    return when (discovery) {
      is SimulatorReply.Received -> {
        if (discovery.interrupted) Thread.currentThread().interrupt()
        start(SubmissionPin(payment, discovery.value), version, deadline)
      }
      is SimulatorReply.Failed -> {
        if (discovery.interrupted) Thread.currentThread().interrupt()
        SubmissionResult.ProviderFailure(discovery.failure, null)
      }
    }
  }

  private fun start(pin: SubmissionPin, version: Long, deadline: Long): SubmissionResult {
    val budget = remaining(deadline) ?: return unsent(null)
    val start = store.start(pin, version, budget, budget.plus(settings.evidenceTimeout))
    return if (start == "STARTED") {
      try {
        send(pin, deadline)
      } finally {
        store.closeDispatchOnExit(pin, settings.evidenceTimeout)
      }
    } else {
      SubmissionResult.Rejection.valueOf(start)
    }
  }

  private fun send(pin: SubmissionPin, deadline: Long): SubmissionResult {
    var attempt = 1L
    var result = sendOnce(pin, attempt, deadline)
    while (retryAllowed(result, attempt) && backoff(deadline)) {
      val budget = remaining(deadline) ?: break
      log.info("Provider retry after transport failure")
      attempt = store.allocate(pin, attempt, budget)
      if (attempt == 0L) return SubmissionResult.Rejection.ATTEMPT_NOT_AUTHORIZED
      result = sendOnce(pin, attempt, deadline)
    }
    return result
  }

  private fun sendOnce(pin: SubmissionPin, attempt: Long, deadline: Long): SubmissionResult {
    val budget = remaining(deadline) ?: return unsent(attempt)
    val outcome = client.submit(
      pin.instance,
      pin.payment.providerRequestId,
      pin.payment.intent,
      budget.coerceAtMost(settings.attempt),
    ) { remaining(deadline) }
    return if (outcome == null) unsent(attempt) else observe(pin, attempt, outcome)
  }

  private fun retryAllowed(result: SubmissionResult, attempt: Long): Boolean =
    result is SubmissionResult.ProviderFailure && result.failure.retryable && attempt < settings.maxAttempts

  private fun observe(
    pin: SubmissionPin,
    attempt: Long,
    reply: SimulatorReply<PaymentObservation.Snapshot>,
  ): SubmissionResult {
    val interrupted = Thread.interrupted() || when (reply) {
      is SimulatorReply.Received -> reply.interrupted
      is SimulatorReply.Failed -> reply.interrupted
    }
    try {
      val observation = when (reply) {
        is SimulatorReply.Received -> reply.value
        is SimulatorReply.Failed -> PaymentObservation.Ambiguous(attempt).takeIf { reply.failure.ambiguous }
      }
      if (observation != null) {
        val result = store.record(pin, observation, settings.evidenceTimeout)
        if (result !in setOf("RECORDED", "ALREADY_RECORDED")) return SubmissionResult.EvidenceRejected(result)
      }
      return when (reply) {
        is SimulatorReply.Received -> SubmissionResult.Confirmed(reply.value)
        is SimulatorReply.Failed -> {
          log.info("Provider attempt ended with {}", reply.failure)
          SubmissionResult.ProviderFailure(reply.failure, attempt)
        }
      }
    } finally {
      if (interrupted) Thread.currentThread().interrupt()
    }
  }

  private fun backoff(deadline: Long): Boolean {
    val budget = remaining(deadline) ?: return false
    val delay = ThreadLocalRandom.current().nextLong(settings.minBackoff.toNanos(), settings.maxBackoff.toNanos() + 1)
    return if (delay >= budget.toNanos()) false else waitForBackoff(delay)
  }

  private fun unsent(attempt: Long?): SubmissionResult.Unsent =
    SubmissionResult.Unsent(attempt, Thread.currentThread().isInterrupted).also { log.info("Provider handoff stopped") }
}

private fun waitForBackoff(delay: Long): Boolean = try {
  TimeUnit.NANOSECONDS.sleep(delay)
  true
} catch (_: InterruptedException) {
  Thread.currentThread().interrupt()
  false
}

private fun remaining(deadline: Long): Duration? =
  (deadline - System.nanoTime()).takeIf { it > 0 && !Thread.currentThread().isInterrupted }?.let(Duration::ofNanos)
