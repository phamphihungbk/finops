package com.finops.payment.internal.recovery

import com.finops.payment.PaymentObservation
import com.finops.payment.ProviderIntent
import com.finops.payment.ProviderRequestId
import com.finops.shared.Currency
import com.finops.shared.Money
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

internal data class RecoveryClaim(val id: Long, val token: UUID, val deadline: Long) {
  fun remaining(): Duration = Duration.ofNanos((deadline - System.nanoTime()).coerceAtLeast(0))
}

internal data class RecoveryAction(
  val instance: UUID?,
  val request: ProviderRequestId,
  val intent: ProviderIntent,
  val resolved: Boolean,
  val local: Boolean,
)

internal enum class RecoveryReason {
  PENDING,
  NOT_EXECUTED,
  STALE,
  STATUS_UNAVAILABLE,
  APPLY_DISABLED,
  PIN_MISMATCH,
  EVIDENCE_CONFLICT,
}

@Repository
internal class RecoveryStore(private val jdbc: JdbcTemplate, private val manager: PlatformTransactionManager) {
  fun claim(worker: UUID, provider: Boolean, apply: Boolean, settings: RecoverySettings): RecoveryClaim? {
    val deadline = System.nanoTime() + settings.lease.toNanos()
    return transaction("claim", settings.databaseTimeout) {
      jdbc.query(
        "select id, claim_token from finops.claim_payment_recovery(?, ?, ?, ?, ?, ?, ?)",
        { row, _ -> RecoveryClaim(row.getLong(1), row.getObject(2, UUID::class.java), deadline) },
        worker, provider, apply, settings.maxAttempts, settings.lease.toMillis(),
        settings.initialDelay.toMillis(), settings.maxDelay.toMillis(),
      ).singleOrNull()
    }
  }

  fun read(claim: RecoveryClaim, timeout: Duration): RecoveryAction? = transaction("read", timeout) {
    jdbc.query(
      "select * from finops.read_payment_recovery_claim(?, ?)",
      { row, _ ->
        RecoveryAction(
          row.getObject("instance", UUID::class.java),
          ProviderRequestId(row.getObject("provider_request_id", UUID::class.java)),
          ProviderIntent(
            row.getString("beneficiary_reference"),
            Money.ofMinorUnits(row.getLong("amount_minor"), Currency.valueOf(row.getString("currency"))),
          ),
          row.getBoolean("resolved"),
          row.getString("work_kind") == "REVERSAL" || row.getBoolean("terminal"),
        )
      },
      claim.id,
      claim.token,
    ).singleOrNull()
  }

  fun record(claim: RecoveryClaim, snapshot: PaymentObservation.Snapshot, timeout: Duration): String? =
    transaction("evidence", timeout) {
      jdbc.queryForObject(
        "select finops.record_recovered_payment_snapshot(?, ?, ?, ?, ?, ?, ?, ?)", String::class.java,
        claim.id, claim.token, snapshot.requestId.value, snapshot.intent.beneficiaryReference,
        snapshot.intent.amount.minorUnits, snapshot.intent.amount.currency.code,
        snapshot.outcome.name, snapshot.revision,
      )
    }

  fun apply(claim: RecoveryClaim, timeout: Duration): String? = transaction("apply", timeout) {
    jdbc.queryForObject("select finops.apply_recovered_payment(?, ?)", String::class.java, claim.id, claim.token)
  }

  fun finish(claim: RecoveryClaim, reason: RecoveryReason?, maxAttempts: Int, timeout: Duration): String? =
    transaction("finish", timeout) {
      jdbc.queryForObject(
        "select finops.finish_payment_recovery(?, ?, ?, ?)",
        String::class.java,
        claim.id,
        claim.token,
        reason?.name,
        maxAttempts,
      )
    }

  private fun <T> transaction(operation: String, timeout: Duration, work: () -> T): T? {
    check(
      !TransactionSynchronizationManager.isActualTransactionActive() &&
        TransactionSynchronizationManager.getResourceMap().isEmpty(),
    ) { "Recovery requires its own transaction" }
    val millis = timeout.toMillis().coerceAtLeast(1)
    return TransactionTemplate(manager).apply {
      setName("payment-recovery-$operation")
      isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
      this.timeout = (TimeUnit.MILLISECONDS.toSeconds(millis - 1) + 1).toInt()
    }.execute {
      jdbc.queryForObject("select set_config('statement_timeout', ?, true)", String::class.java, "${millis}ms")
      work()
    }
  }
}
