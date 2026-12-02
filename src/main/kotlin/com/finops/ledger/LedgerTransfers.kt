package com.finops.ledger

import com.finops.account.AccountId
import com.finops.ledger.internal.PostgresLedgerRepository
import com.finops.shared.Money
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

enum class LedgerTransferRejection {
  INSUFFICIENT_FUNDS,
  BALANCE_LIMIT,
}

class LedgerTransferRejected(val reason: LedgerTransferRejection) : RuntimeException(reason.name)

@Service
class LedgerTransfers internal constructor(private val ledger: PostgresLedgerRepository) {
  /** The caller holds both Account locks. Rejections must roll back the enclosing transaction. */
  @Transactional(propagation = Propagation.MANDATORY)
  fun post(source: AccountId, destination: AccountId, amount: Money, details: JournalDetails) {
    require(source != destination && amount.isPositive && details.currency == amount.currency)
    require(details.source == JournalSource.INTERNAL_TRANSFER)
    val debit = ledger.findLiability(source)
      ?: throw LedgerTransferRejected(LedgerTransferRejection.INSUFFICIENT_FUNDS)
    val credit = ledger.provisionLiability(destination, amount.currency, details.recordedAt)
    check(debit.currency == amount.currency && credit.currency == amount.currency)
    val booked = ledger.lockTransferBalances(debit.id, credit.id)
    check(booked.size == 2) { "A transfer balance projection is missing" }
    val rejection = when {
      booked.getValue(debit.id) < amount.minorUnits -> LedgerTransferRejection.INSUFFICIENT_FUNDS
      booked.getValue(credit.id) > Long.MAX_VALUE - amount.minorUnits -> LedgerTransferRejection.BALANCE_LIMIT
      else -> null
    }
    if (rejection != null) throw LedgerTransferRejected(rejection)
    val journal = JournalEntry.create(
      details,
      listOf(
        Posting(1, debit.id, PostingDirection.DEBIT, amount),
        Posting(2, credit.id, PostingDirection.CREDIT, amount),
      ),
    )
    check(ledger.claim(details)) { "Transfer journal correlation already exists" }
    ledger.writeAndSeal(journal)
  }
}
