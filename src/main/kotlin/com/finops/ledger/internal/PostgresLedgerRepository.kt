package com.finops.ledger.internal

import com.finops.account.AccountId
import com.finops.ledger.JournalDetails
import com.finops.ledger.JournalEntry
import com.finops.ledger.JournalEntryId
import com.finops.ledger.JournalSource
import com.finops.ledger.LedgerAccountId
import com.finops.ledger.LedgerHistoryLine
import com.finops.ledger.Posting
import com.finops.ledger.PostingDirection
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finopsdb.jooq.Tables.JOURNAL_ENTRY
import com.finopsdb.jooq.Tables.LEDGER_ACCOUNT
import com.finopsdb.jooq.Tables.LEDGER_HOLD
import com.finopsdb.jooq.Tables.LEDGER_POSTING
import com.finopsdb.jooq.Tables.LOCK_TRANSFER_BALANCES
import com.finopsdb.jooq.tables.records.JournalEntryRecord
import com.finopsdb.jooq.tables.records.LedgerAccountRecord
import com.finopsdb.jooq.tables.records.LedgerPostingRecord
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Repository

internal data class LockedTransferBalances(val availableDebit: Long, val bookedCredit: Long)

@Repository
internal class PostgresLedgerRepository(private val db: DSLContext) {
  fun claim(details: JournalDetails): Boolean = db.insertInto(JOURNAL_ENTRY)
    .set(JOURNAL_ENTRY.ID, details.id.value)
    .set(JOURNAL_ENTRY.SOURCE_TYPE, details.source.name)
    .set(JOURNAL_ENTRY.BUSINESS_REFERENCE, details.businessReference)
    .set(JOURNAL_ENTRY.CURRENCY, details.currency.code)
    .set(JOURNAL_ENTRY.EFFECTIVE_AT, details.effectiveAt.atOffset(ZoneOffset.UTC))
    .set(JOURNAL_ENTRY.RECORDED_AT, details.recordedAt.atOffset(ZoneOffset.UTC))
    .onConflict(JOURNAL_ENTRY.SOURCE_TYPE, JOURNAL_ENTRY.BUSINESS_REFERENCE)
    .doNothing()
    .execute() == 1

  fun simulatedCash(currency: Currency): LedgerAccount = checkNotNull(
    db.selectFrom(LEDGER_ACCOUNT)
      .where(LEDGER_ACCOUNT.PURPOSE.eq(LedgerAccountPurpose.SIMULATED_CASH.name))
      .and(LEDGER_ACCOUNT.CURRENCY.eq(currency.code))
      .fetchOne()?.toAccount(),
  ) { "Simulated cash ledger account is missing" }

  fun findLiability(owner: AccountId): LedgerAccount? =
    db.selectFrom(LEDGER_ACCOUNT).where(LEDGER_ACCOUNT.CUSTOMER_ACCOUNT_ID.eq(owner.value)).fetchOne()?.toAccount()

  fun lockTransferBalances(debit: LedgerAccountId, credit: LedgerAccountId): LockedTransferBalances {
    val booked = db.selectFrom(LOCK_TRANSFER_BALANCES(debit.value, credit.value)).fetch().associate {
      LedgerAccountId(checkNotNull(it.ledgerAccountId)) to checkNotNull(it.bookedMinor)
    }
    check(booked.size == 2) { "A transfer balance projection is missing" }
    // Read the active hold sum in a new statement after both balance locks are granted.
    val held = db.select(DSL.sum(LEDGER_HOLD.AMOUNT_MINOR))
      .from(LEDGER_HOLD)
      .where(LEDGER_HOLD.LEDGER_ACCOUNT_ID.eq(debit.value).and(LEDGER_HOLD.STATUS.eq("ACTIVE")))
      .fetchSingle().value1()?.longValueExact() ?: 0L
    return LockedTransferBalances(booked.getValue(debit) - held, booked.getValue(credit))
  }

  fun provisionLiability(owner: AccountId, currency: Currency, now: Instant): LedgerAccount {
    val account = LedgerAccount(
      LedgerAccountId(UUID.randomUUID()),
      LedgerAccountPurpose.CUSTOMER_DEPOSIT,
      currency,
      owner,
      now,
    )
    db.insertInto(LEDGER_ACCOUNT)
      .set(LEDGER_ACCOUNT.ID, account.id.value)
      .set(LEDGER_ACCOUNT.CODE, account.code)
      .set(LEDGER_ACCOUNT.CLASSIFICATION, account.classification.name)
      .set(LEDGER_ACCOUNT.PURPOSE, account.purpose.name)
      .set(LEDGER_ACCOUNT.CURRENCY, currency.code)
      .set(LEDGER_ACCOUNT.CUSTOMER_ACCOUNT_ID, owner.value)
      .set(LEDGER_ACCOUNT.CREATED_AT, now.atOffset(ZoneOffset.UTC))
      .onConflict(LEDGER_ACCOUNT.CUSTOMER_ACCOUNT_ID)
      .doNothing()
      .execute()
    return checkNotNull(findLiability(owner))
  }

  fun writeAndSeal(entry: JournalEntry) {
    for (posting in entry.postings) {
      db.insertInto(LEDGER_POSTING)
        .set(LEDGER_POSTING.JOURNAL_ENTRY_ID, entry.details.id.value)
        .set(LEDGER_POSTING.LINE_NUMBER, posting.lineNumber)
        .set(LEDGER_POSTING.LEDGER_ACCOUNT_ID, posting.ledgerAccountId.value)
        .set(LEDGER_POSTING.CURRENCY, posting.amount.currency.code)
        .set(LEDGER_POSTING.DIRECTION, posting.direction.name)
        .set(LEDGER_POSTING.AMOUNT_MINOR, posting.amount.minorUnits)
        .execute()
    }
    val updated = db.update(JOURNAL_ENTRY)
      .set(JOURNAL_ENTRY.SEALED, true)
      .where(JOURNAL_ENTRY.ID.eq(entry.details.id.value))
      .execute()
    check(updated == 1) { "Journal seal must affect one row" }
  }

  fun findJournal(id: JournalEntryId): JournalEntry? {
    val header = db.selectFrom(JOURNAL_ENTRY)
      .where(JOURNAL_ENTRY.ID.eq(id.value).and(JOURNAL_ENTRY.SEALED.isTrue))
      .fetchOne() ?: return null
    val postings = db.selectFrom(LEDGER_POSTING)
      .where(LEDGER_POSTING.JOURNAL_ENTRY_ID.eq(id.value))
      .orderBy(LEDGER_POSTING.LINE_NUMBER.asc())
      .fetch { it.toPosting() }
    return JournalEntry.create(header.toDetails(), postings)
  }

  fun history(accountId: LedgerAccountId, limit: Int, offset: Int): List<LedgerHistoryLine> =
    db.select(LEDGER_POSTING.asterisk(), JOURNAL_ENTRY.RECORDED_AT)
      .from(LEDGER_POSTING)
      .join(JOURNAL_ENTRY).on(JOURNAL_ENTRY.ID.eq(LEDGER_POSTING.JOURNAL_ENTRY_ID))
      .where(LEDGER_POSTING.LEDGER_ACCOUNT_ID.eq(accountId.value).and(JOURNAL_ENTRY.SEALED.isTrue))
      .orderBy(JOURNAL_ENTRY.RECORDED_AT.desc(), JOURNAL_ENTRY.ID.desc(), LEDGER_POSTING.LINE_NUMBER.asc())
      .limit(limit)
      .offset(offset)
      .fetch {
        LedgerHistoryLine(
          JournalEntryId(checkNotNull(it[LEDGER_POSTING.JOURNAL_ENTRY_ID])),
          checkNotNull(it[JOURNAL_ENTRY.RECORDED_AT]).toInstant(),
          it.into(LEDGER_POSTING).toPosting(),
        )
      }

  private fun JournalEntryRecord.toDetails(): JournalDetails = JournalDetails(
    id = JournalEntryId(checkNotNull(id)),
    source = JournalSource.valueOf(checkNotNull(sourceType)),
    businessReference = checkNotNull(businessReference),
    currency = Currency.fromCode(checkNotNull(currency)),
    effectiveAt = checkNotNull(effectiveAt).toInstant(),
    recordedAt = checkNotNull(recordedAt).toInstant(),
  )

  private fun LedgerPostingRecord.toPosting(): Posting = Posting(
    lineNumber = checkNotNull(lineNumber),
    ledgerAccountId = LedgerAccountId(checkNotNull(ledgerAccountId)),
    direction = PostingDirection.valueOf(checkNotNull(direction)),
    amount = Money.ofMinorUnits(checkNotNull(amountMinor), Currency.fromCode(checkNotNull(currency))),
  )
}

private fun LedgerAccountRecord.toAccount(): LedgerAccount = LedgerAccount(
  id = LedgerAccountId(checkNotNull(id)),
  purpose = LedgerAccountPurpose.valueOf(checkNotNull(purpose)),
  currency = Currency.fromCode(checkNotNull(currency)),
  customerAccountId = customerAccountId?.let(::AccountId),
  createdAt = checkNotNull(createdAt).toInstant(),
)
