package com.finops.ledger

import com.finops.account.AccountEligibility
import com.finops.account.AccountId
import com.finops.account.LockedAccountEligibility
import com.finops.ledger.internal.PostgresLedgerRepository
import com.finops.shared.Money
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

private const val MAX_HISTORY_PAGE_SIZE = 100

sealed interface FundingResult {
  data class Posted(val journalId: JournalEntryId) : FundingResult
  data object InvalidAmount : FundingResult
  data object AccountNotFound : FundingResult
  data object AccountIneligible : FundingResult
  data object CurrencyMismatch : FundingResult
  data object DuplicateReference : FundingResult
}

data class LedgerHistoryLine(val journalId: JournalEntryId, val recordedAt: Instant, val posting: Posting)

/** Internal application entry point for trusted synthetic funding and ledger queries. */
@Service
class LedgerService internal constructor(
  private val accounts: AccountEligibility,
  private val ledger: PostgresLedgerRepository,
) {
  @Transactional(isolation = Isolation.READ_COMMITTED)
  fun fund(accountId: AccountId, amount: Money, businessReference: UUID): FundingResult {
    if (!amount.isPositive) return FundingResult.InvalidAmount
    return when (val eligibility = accounts.lockEligibility(accountId)) {
      LockedAccountEligibility.Missing -> FundingResult.AccountNotFound
      LockedAccountEligibility.Inactive -> FundingResult.AccountIneligible
      is LockedAccountEligibility.Active -> if (eligibility.currency == amount.currency) {
        postFunding(accountId, amount, businessReference)
      } else {
        FundingResult.CurrencyMismatch
      }
    }
  }

  @Transactional(readOnly = true)
  fun findJournal(id: JournalEntryId): JournalEntry? = ledger.findJournal(id)

  @Transactional(readOnly = true)
  fun history(accountId: LedgerAccountId, limit: Int = 20, offset: Int = 0): List<LedgerHistoryLine> {
    require(limit in 1..MAX_HISTORY_PAGE_SIZE && offset >= 0) { "Invalid ledger history page" }
    return ledger.history(accountId, limit, offset)
  }

  private fun postFunding(accountId: AccountId, amount: Money, businessReference: UUID): FundingResult {
    val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
    val details = JournalDetails(
      JournalEntryId(UUID.randomUUID()),
      JournalSource.SIMULATED_FUNDING,
      businessReference,
      amount.currency,
      now,
      now,
    )
    if (!ledger.claim(details)) return FundingResult.DuplicateReference
    val cash = ledger.simulatedCash(amount.currency)
    val liability = ledger.provisionLiability(accountId, amount.currency, now)
    val journal = JournalEntry.create(
      details,
      listOf(
        Posting(1, cash.id, PostingDirection.DEBIT, amount),
        Posting(2, liability.id, PostingDirection.CREDIT, amount),
      ),
    )
    ledger.writeAndSeal(journal)
    return FundingResult.Posted(details.id)
  }
}
