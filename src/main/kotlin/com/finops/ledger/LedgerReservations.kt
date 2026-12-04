package com.finops.ledger

import com.finops.account.CustomerId
import com.finops.shared.Currency
import com.finops.shared.Money
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

data class LedgerHold(val paymentId: UUID, val ledgerAccount: LedgerAccountId, val amount: Money)

sealed interface ReservationResult {
  data class Reserved(val hold: LedgerHold) : ReservationResult
  data class Cancelled(val hold: LedgerHold) : ReservationResult

  enum class Rejection : ReservationResult {
    INVALID_INPUT,
    SOURCE_UNAVAILABLE,
    SOURCE_INELIGIBLE,
    ILLEGAL_TRANSITION,
    STALE_VERSION,
    INSUFFICIENT_FUNDS,
    LIMIT_EXCEEDED,
    RISK_DENIED,
    RISK_UNAVAILABLE,
  }
}

@Service
class LedgerReservations internal constructor(private val jdbc: JdbcTemplate) {
  @Transactional(propagation = Propagation.MANDATORY)
  fun reserve(actor: CustomerId, id: UUID, expectedVersion: Long, authorize: () -> Unit = {}): ReservationResult =
    change(actor, id, expectedVersion, "RESERVE", authorize)

  @Transactional(propagation = Propagation.MANDATORY)
  fun cancel(actor: CustomerId, id: UUID, expectedVersion: Long): ReservationResult =
    change(actor, id, expectedVersion, "CANCEL")

  private fun change(
    actor: CustomerId,
    id: UUID,
    version: Long,
    operation: String,
    authorize: () -> Unit = {},
  ): ReservationResult {
    val result = checkNotNull(
      jdbc.queryForObject(
        "select finops.change_balance_reservation(?, ?, ?, ?)",
        String::class.java,
        id,
        actor.value,
        version,
        operation,
      ),
    )
    if (result == "RESERVED") authorize()
    return when (result) {
      "RESERVED", "ALREADY_RESERVED" -> ReservationResult.Reserved(hold(id))
      "CANCELLED", "ALREADY_CANCELLED" -> ReservationResult.Cancelled(hold(id))
      else -> ReservationResult.Rejection.valueOf(result)
    }
  }

  private fun hold(id: UUID): LedgerHold = checkNotNull(
    jdbc.queryForObject(
      "select ledger_account_id, currency, amount_minor from finops.ledger_hold where payment_id = ?",
      { row, _ ->
        LedgerHold(
          id,
          LedgerAccountId(row.getObject("ledger_account_id", UUID::class.java)),
          Money.ofMinorUnits(row.getLong("amount_minor"), Currency.fromCode(row.getString("currency"))),
        )
      },
      id,
    ),
  )
}
