package com.finops.payment.internal.settlement

import com.finops.payment.PaymentId
import com.finops.payment.ProviderRequestId
import com.finops.payment.internal.ProviderReversalConfirmation
import com.finops.shared.Currency
import com.finops.shared.Money
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

internal data class SettledPayment(val request: ProviderRequestId, val instance: UUID, val amount: Money)

@Repository
internal class ReversalConfirmationStore(
  private val jdbc: JdbcTemplate,
  private val manager: PlatformTransactionManager,
) {
  fun settled(id: PaymentId): SettledPayment? = jdbc.query(
    """
    select provider_request_id, simulator_instance_id, amount_minor, currency from finops.payment
    where id = ? and lifecycle in ('SETTLED', 'REVERSED')
    """.trimIndent(),
    { row, _ ->
      SettledPayment(
        ProviderRequestId(row.getObject("provider_request_id", UUID::class.java)),
        row.getObject("simulator_instance_id", UUID::class.java),
        Money.ofMinorUnits(row.getLong("amount_minor"), Currency.fromCode(row.getString("currency"))),
      )
    },
    id.value,
  ).singleOrNull()

  fun record(id: PaymentId, instance: UUID, value: ProviderReversalConfirmation, budget: Duration): String {
    val millis = budget.toMillis().coerceAtLeast(1)
    val transaction = TransactionTemplate(manager).apply {
      setName("payment-reversal-confirmation")
      isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
      timeout = (TimeUnit.MILLISECONDS.toSeconds(millis - 1) + 1).toInt()
    }
    return checkNotNull(
      transaction.execute { status ->
        check(status.isNewTransaction)
        jdbc.queryForObject("select set_config('statement_timeout', ?, true)", String::class.java, "${millis}ms")
        jdbc.queryForObject(
          "select finops.record_payment_reversal_confirmation(?, ?, ?, ?, ?, ?)",
          String::class.java,
          id.value,
          value.reversalId,
          instance,
          value.requestId.value,
          value.amount.minorUnits,
          value.amount.currency.code,
        )
      },
    )
  }
}
