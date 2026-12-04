package com.finops.payment.internal.recovery

import com.finops.payment.PaymentObservation
import com.finops.payment.ProviderIntent
import com.finops.payment.ProviderRequestId
import com.finops.payment.internal.provider.HttpFailure
import com.finops.payment.internal.provider.ProviderSettings
import com.finops.payment.internal.provider.SimulatorHttpClient
import com.finops.payment.internal.provider.SimulatorReply
import com.finops.shared.sqlState
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.dao.DataAccessException
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.transaction.TransactionException

private const val INITIAL_DELAY_SECONDS = 5L
private const val MAX_DELAY_MINUTES = 5L
private const val LEASE_SECONDS = 30L
private const val DATABASE_TIMEOUT_SECONDS = 3L
private const val MAX_CONFIGURED_ATTEMPTS = 1000

@ConfigurationProperties("finops.payment.recovery")
internal data class RecoverySettings(
  val maxAttempts: Int = 8,
  val initialDelay: Duration = Duration.ofSeconds(INITIAL_DELAY_SECONDS),
  val maxDelay: Duration = Duration.ofMinutes(MAX_DELAY_MINUTES),
  val lease: Duration = Duration.ofSeconds(LEASE_SECONDS),
  val databaseTimeout: Duration = Duration.ofSeconds(DATABASE_TIMEOUT_SECONDS),
) {
  init {
    val valid = Duration.ofMillis(1)..Duration.ofHours(1)
    require(maxAttempts in 1..MAX_CONFIGURED_ATTEMPTS)
    require(initialDelay in valid && maxDelay in initialDelay..valid.endInclusive)
    require(lease in valid && databaseTimeout in valid)
  }
}

internal fun interface RecoveryStatus {
  fun read(
    instance: UUID,
    request: ProviderRequestId,
    intent: ProviderIntent,
    timeout: Duration,
  ): SimulatorReply<PaymentObservation.Snapshot?>
}

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableConfigurationProperties(RecoverySettings::class)
@ConditionalOnProperty(prefix = "finops.payment.recovery", name = ["enabled"], havingValue = "true")
internal class RecoveryConfiguration {
  @Bean
  fun paymentRecoveryWorker(
    store: RecoveryStore,
    settings: RecoverySettings,
    simulator: ObjectProvider<SimulatorHttpClient>,
    provider: ObjectProvider<ProviderSettings>,
    @Value("\${finops.payment.settlement.enabled:false}") applyEnabled: Boolean,
  ): PaymentRecoveryWorker {
    val status = simulator.ifAvailable?.let { client ->
      val budget = provider.getObject().attempt
      RecoveryStatus { instance, request, intent, timeout ->
        client.status(instance, request, intent, timeout.coerceAtMost(budget))
      }
    }
    return PaymentRecoveryWorker(store, settings, status, applyEnabled)
  }
}

internal class PaymentRecoveryWorker(
  private val store: RecoveryStore,
  private val settings: RecoverySettings,
  private val status: RecoveryStatus?,
  private val applyEnabled: Boolean,
  private val worker: UUID = UUID.randomUUID(),
) {
  private val busy = AtomicBoolean()
  private val log = LoggerFactory.getLogger(javaClass)

  @Scheduled(fixedDelayString = "\${finops.payment.recovery.poll-interval:1s}")
  fun poll() {
    if (!busy.compareAndSet(false, true)) return
    try {
      val claim = store.claim(worker, status != null, applyEnabled, settings) ?: return
      val action = read(claim)
      if (action != null && !applyLocally(claim, action)) probe(claim, action)
    } catch (failure: DataAccessException) {
      log.debug("Payment recovery stopped for database SQLSTATE {}", failure.sqlState())
    } catch (_: TransactionException) {
      log.warn("Payment recovery transaction outcome could not be confirmed")
    } finally {
      busy.set(false)
    }
  }

  private fun read(claim: RecoveryClaim): RecoveryAction? = databaseBudget(claim)?.let { store.read(claim, it) }

  private fun applyLocally(claim: RecoveryClaim, action: RecoveryAction): Boolean = when {
    action.resolved -> true.also { finish(claim, null) }
    !action.local -> false
    applyEnabled -> true.also { databaseBudget(claim)?.let { store.apply(claim, it) } }
    else -> true.also { finish(claim, RecoveryReason.APPLY_DISABLED) }
  }

  private fun probe(claim: RecoveryClaim, action: RecoveryAction) {
    val lookup = checkNotNull(status)
    val instance = action.instance ?: return finish(claim, RecoveryReason.PIN_MISMATCH)
    val budget = claim.remaining().takeUnless(Duration::isZero) ?: return
    when (val reply = lookup.read(instance, action.request, action.intent, budget)) {
      is SimulatorReply.Received -> try {
        record(claim, reply.value)
      } finally {
        if (reply.interrupted) Thread.currentThread().interrupt()
      }
      is SimulatorReply.Failed -> {
        if (reply.interrupted) {
          Thread.currentThread().interrupt()
        } else {
          resolveOrFinish(claim, reply.failure.recoveryReason())
        }
      }
    }
  }

  private fun record(claim: RecoveryClaim, snapshot: PaymentObservation.Snapshot?) {
    val result = snapshot?.let { data -> databaseBudget(claim)?.let { store.record(claim, data, it) } }
    val reason = when (result) {
      null -> RecoveryReason.NOT_EXECUTED
      "RECORDED", "ALREADY_RECORDED" -> RecoveryReason.PENDING
      "STALE_EVIDENCE" -> RecoveryReason.STALE
      "ILLEGAL_TRANSITION" -> RecoveryReason.STATUS_UNAVAILABLE
      else -> RecoveryReason.EVIDENCE_CONFLICT
    }
    resolveOrFinish(claim, reason)
  }

  private fun resolveOrFinish(claim: RecoveryClaim, reason: RecoveryReason) {
    // A pin or evidence conflict must remain visible even if terminal evidence arrived during HTTP.
    val conflict = reason == RecoveryReason.PIN_MISMATCH || reason == RecoveryReason.EVIDENCE_CONFLICT
    if (conflict || read(claim)?.let { applyLocally(claim, it) } != true) finish(claim, reason)
  }

  private fun finish(claim: RecoveryClaim, reason: RecoveryReason?) {
    databaseBudget(claim)?.let { store.finish(claim, reason, settings.maxAttempts, it) }
  }

  private fun databaseBudget(claim: RecoveryClaim): Duration? =
    claim.remaining().coerceAtMost(settings.databaseTimeout).takeUnless(Duration::isZero)
}

private fun HttpFailure.recoveryReason() = when (this) {
  HttpFailure.INSTANCE_MISMATCH -> RecoveryReason.PIN_MISMATCH
  HttpFailure.INVALID_RESPONSE, HttpFailure.INTENT_CONFLICT -> RecoveryReason.EVIDENCE_CONFLICT
  else -> RecoveryReason.STATUS_UNAVAILABLE
}
