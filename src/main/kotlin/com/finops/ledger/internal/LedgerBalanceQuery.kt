package com.finops.ledger.internal

import com.finops.account.AccountId
import com.finops.account.AccountOwnership
import com.finops.account.CustomerId
import com.finops.ledger.AccountBalance
import com.finops.shared.Money
import com.finopsdb.jooq.Tables.LEDGER_ACCOUNT
import com.finopsdb.jooq.Tables.LEDGER_ACCOUNT_BALANCE
import org.jooq.DSLContext
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

internal class BalanceIntegrityException : IllegalStateException("Customer balance projection is incomplete or invalid")

@Service
internal class LedgerBalanceQuery(private val ownership: AccountOwnership, private val db: DSLContext) {
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  fun findOwned(accountId: AccountId, customerId: CustomerId): AccountBalance? {
    val currency = ownership.ownedCurrency(accountId, customerId) ?: return null
    val projection = db.select(LEDGER_ACCOUNT.CURRENCY, LEDGER_ACCOUNT_BALANCE.BOOKED_MINOR)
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
    return AccountBalance(accountId, Money.ofMinorUnits(minor, currency))
  }
}
