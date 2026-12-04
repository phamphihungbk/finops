package com.finops.ledger

import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

sealed interface PaymentEffect {
  data class Settled(val journal: JournalEntryId) : PaymentEffect
  data object Released : PaymentEffect
  data class Reversed(val journal: JournalEntryId) : PaymentEffect

  enum class Rejection : PaymentEffect {
    DISABLED,
    NOT_FOUND,
    INELIGIBLE,
    EVIDENCE_MISMATCH,
    STALE_VERSION,
    BALANCE_RANGE,
  }
}

/** SQL guards coordinate the Payment state, hold, and Ledger journal on the caller's transaction. */
@Service
class LedgerPaymentEffects internal constructor(private val jdbc: JdbcTemplate) {
  @Transactional(propagation = Propagation.MANDATORY)
  fun applyOutcome(payment: UUID, request: UUID, revision: Long, version: Long): PaymentEffect =
    effect("select * from finops.apply_payment_outcome(?, ?, ?, ?)", payment, request, revision, version)

  @Transactional(propagation = Propagation.MANDATORY)
  fun applyReversal(payment: UUID, reversal: UUID, version: Long): PaymentEffect =
    effect("select * from finops.apply_payment_reversal(?, ?, ?)", payment, reversal, version)

  private fun effect(sql: String, vararg arguments: Any): PaymentEffect = checkNotNull(
    jdbc.queryForObject(
      sql,
      { row, _ ->
        when (val result = row.getString("result")) {
          "SUCCEEDED" -> PaymentEffect.Settled(JournalEntryId(row.getObject("journal_id", UUID::class.java)))
          "REJECTED" -> PaymentEffect.Released
          "REVERSED" -> PaymentEffect.Reversed(JournalEntryId(row.getObject("journal_id", UUID::class.java)))
          else -> PaymentEffect.Rejection.valueOf(result)
        }
      },
      *arguments,
    ),
  )
}
