package com.finops.ledger.internal

import com.finops.account.AccountId
import com.finops.account.AccountOwnership
import com.finops.account.CustomerId
import com.finops.ledger.AccountBalance
import com.finops.shared.Money
import com.finopsdb.jooq.Tables.LEDGER_ACCOUNT
import com.finopsdb.jooq.Tables.LEDGER_ACCOUNT_BALANCE
import com.finopsdb.jooq.Tables.LEDGER_HOLD
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

internal class BalanceIntegrityException : IllegalStateException("Customer balance projection is incomplete or invalid")

@Service
internal class LedgerBalanceQuery(private val ownership: AccountOwnership, private val db: DSLContext) {
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  fun findOwned(accountId: AccountId, customerId: CustomerId): AccountBalance? {
    val currency = ownership.ownedCurrency(accountId, customerId) ?: return null
    val heldMinor = DSL.field(
      DSL.select(DSL.sum(LEDGER_HOLD.AMOUNT_MINOR)).from(LEDGER_HOLD)
        .where(LEDGER_HOLD.LEDGER_ACCOUNT_ID.eq(LEDGER_ACCOUNT.ID).and(LEDGER_HOLD.STATUS.eq("ACTIVE"))),
    )
    val projection = db.select(LEDGER_ACCOUNT.CURRENCY, LEDGER_ACCOUNT_BALANCE.BOOKED_MINOR, heldMinor)
      .from(LEDGER_ACCOUNT)
      .leftJoin(LEDGER_ACCOUNT_BALANCE).on(LEDGER_ACCOUNT_BALANCE.LEDGER_ACCOUNT_ID.eq(LEDGER_ACCOUNT.ID))
      .where(LEDGER_ACCOUNT.CUSTOMER_ACCOUNT_ID.eq(accountId.value))
      .fetchOne()
    val minor = if (projection == null) {
      0L
    } else {
      val stored = projection[LEDGER_ACCOUNT_BALANCE.BOOKED_MINOR]
      if (stored == null || stored < 0 || projection[LEDGER_ACCOUNT.CURRENCY] != currency.code) {
        throw BalanceIntegrityException()
      }
      stored
    }
    val held = projection?.get(heldMinor)?.longValueExact() ?: 0L
    if (held < 0 || held > minor) throw BalanceIntegrityException()
    return AccountBalance(accountId, Money.ofMinorUnits(minor, currency), Money.ofMinorUnits(minor - held, currency))
  }
}
