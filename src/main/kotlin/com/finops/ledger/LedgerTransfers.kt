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
    checkBalances(debit.id, credit.id, amount.minorUnits)
    write(
      details,
      listOf(
        Posting(1, debit.id, PostingDirection.DEBIT, amount),
        Posting(2, credit.id, PostingDirection.CREDIT, amount),
      ),
    )
  }

  /** The caller holds both Account locks for the original transfer. */
  @Transactional(propagation = Propagation.MANDATORY)
  fun reverse(originalId: JournalEntryId, details: JournalDetails) {
    val original = checkNotNull(ledger.findJournal(originalId)) { "Original transfer journal is missing" }
    check(original.details.source == JournalSource.INTERNAL_TRANSFER)
    check(details.source == JournalSource.TRANSFER_REVERSAL && details.currency == original.details.currency)
    val debit = original.postings.single { it.direction == PostingDirection.CREDIT }
    val credit = original.postings.single { it.direction == PostingDirection.DEBIT }
    checkBalances(debit.ledgerAccountId, credit.ledgerAccountId, debit.amount.minorUnits)
    write(
      details,
      listOf(debit.copy(direction = PostingDirection.DEBIT), credit.copy(direction = PostingDirection.CREDIT)),
    )
  }

  private fun checkBalances(debit: LedgerAccountId, credit: LedgerAccountId, minorUnits: Long) {
    val booked = ledger.lockTransferBalances(debit, credit)
    check(booked.size == 2) { "A transfer balance projection is missing" }
    val rejection = when {
      booked.getValue(debit) < minorUnits -> LedgerTransferRejection.INSUFFICIENT_FUNDS
      booked.getValue(credit) > Long.MAX_VALUE - minorUnits -> LedgerTransferRejection.BALANCE_LIMIT
      else -> null
    }
    if (rejection != null) throw LedgerTransferRejected(rejection)
  }

  private fun write(details: JournalDetails, postings: List<Posting>) {
    val journal = JournalEntry.create(details, postings)
    check(ledger.claim(details)) { "Transfer journal correlation already exists" }
    ledger.writeAndSeal(journal)
  }
}
