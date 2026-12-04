package com.finops.ledger

import com.finops.shared.Currency
import com.finops.shared.Money
import java.math.BigInteger
import java.time.Instant
import java.util.Collections
import java.util.UUID

enum class PostingDirection {
  DEBIT,
  CREDIT,
}

enum class JournalSource {
  SIMULATED_FUNDING,
  INTERNAL_TRANSFER,
  TRANSFER_REVERSAL,
  PAYMENT_SETTLEMENT,
  PAYMENT_REVERSAL,
}

data class JournalDetails(
  val id: JournalEntryId,
  val source: JournalSource,
  val businessReference: UUID,
  val currency: Currency,
  val effectiveAt: Instant,
  val recordedAt: Instant,
)

class LedgerValidationException(val reason: Reason) : IllegalArgumentException(reason.message) {
  enum class Reason(val message: String) {
    INVALID_LINE("Posting lines must be positive and unique"),
    INVALID_AMOUNT("Posting amounts must be strictly positive"),
    CURRENCY_MISMATCH("Posting and journal currencies must match"),
    MISSING_SIDE("A journal requires a debit and a credit"),
    UNBALANCED("Journal debits and credits must be equal"),
  }
}

data class Posting(
  val lineNumber: Int,
  val ledgerAccountId: LedgerAccountId,
  val direction: PostingDirection,
  val amount: Money,
) {
  init {
    if (lineNumber <= 0) throw LedgerValidationException(LedgerValidationException.Reason.INVALID_LINE)
    if (!amount.isPositive) throw LedgerValidationException(LedgerValidationException.Reason.INVALID_AMOUNT)
  }
}

class JournalEntry private constructor(val details: JournalDetails, val postings: List<Posting>) {
  companion object {
    fun create(details: JournalDetails, postings: List<Posting>): JournalEntry {
      val lines = Collections.unmodifiableList(postings.sortedBy { it.lineNumber })
      validate(lines, details.currency)
      return JournalEntry(details, lines)
    }

    private fun validate(lines: List<Posting>, currency: Currency) {
      if (lines.zipWithNext().any { (first, second) -> first.lineNumber == second.lineNumber }) {
        throw LedgerValidationException(LedgerValidationException.Reason.INVALID_LINE)
      }
      if (lines.any { it.amount.currency != currency }) {
        throw LedgerValidationException(LedgerValidationException.Reason.CURRENCY_MISMATCH)
      }
      validateBalance(lines)
    }

    private fun validateBalance(lines: List<Posting>) {
      val debits = total(lines, PostingDirection.DEBIT)
      val credits = total(lines, PostingDirection.CREDIT)
      if (debits.signum() == 0 || credits.signum() == 0) {
        throw LedgerValidationException(LedgerValidationException.Reason.MISSING_SIDE)
      }
      if (debits != credits) throw LedgerValidationException(LedgerValidationException.Reason.UNBALANCED)
    }

    private fun total(lines: List<Posting>, direction: PostingDirection): BigInteger = lines.asSequence()
      .filter { it.direction == direction }
      .fold(BigInteger.ZERO) { sum, posting -> sum.add(BigInteger.valueOf(posting.amount.minorUnits)) }
  }
}
