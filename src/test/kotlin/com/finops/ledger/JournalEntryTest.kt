package com.finops.ledger

import com.finops.shared.Currency
import com.finops.shared.Money
import java.time.Instant
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

internal val cashId = LedgerAccountId(UUID(0, 1))
internal val customerA = LedgerAccountId(UUID(0, 2))
internal val customerB = LedgerAccountId(UUID(0, 3))

internal fun journalDetails() = JournalDetails(
  JournalEntryId(UUID.randomUUID()),
  JournalSource.SIMULATED_FUNDING,
  UUID.randomUUID(),
  Currency.EUR,
  Instant.EPOCH,
  Instant.EPOCH,
)

internal fun line(number: Int, id: LedgerAccountId, direction: PostingDirection, cents: Long) =
  Posting(number, id, direction, Money.ofMinorUnits(cents, Currency.EUR))

class JournalEntryTest {
  @Test
  fun `funding transfer and withdrawal preserve the institutional accounting equation`() {
    val funding = JournalEntry.create(
      journalDetails(),
      listOf(
        line(1, cashId, PostingDirection.DEBIT, 10_000),
        line(2, customerA, PostingDirection.CREDIT, 10_000),
      ),
    )
    val transfer = JournalEntry.create(
      journalDetails(),
      listOf(
        line(1, customerA, PostingDirection.DEBIT, 3_000),
        line(2, customerB, PostingDirection.CREDIT, 3_000),
      ),
    )
    val withdrawal = JournalEntry.create(
      journalDetails(),
      listOf(
        line(1, customerA, PostingDirection.DEBIT, 2_000),
        line(2, cashId, PostingDirection.CREDIT, 2_000),
      ),
    )

    val entries = listOf(funding, transfer, withdrawal)
    val movements = entries.flatMap { it.postings }.groupBy { it.ledgerAccountId }.mapValues { (id, postings) ->
      val normalSide = if (id == cashId) PostingDirection.DEBIT else PostingDirection.CREDIT
      postings.sumOf { if (it.direction == normalSide) it.amount.minorUnits else -it.amount.minorUnits }
    }
    assertThat(movements).containsExactlyInAnyOrderEntriesOf(
      mapOf(
        cashId to 8_000L,
        customerA to 5_000L,
        customerB to 3_000L,
      ),
    )
  }

  @Test
  fun `multiple postings and repeated accounts can balance beyond the Money range`() {
    val lines = listOf(
      line(1, cashId, PostingDirection.DEBIT, Long.MAX_VALUE),
      line(2, cashId, PostingDirection.DEBIT, Long.MAX_VALUE),
      line(3, customerA, PostingDirection.CREDIT, Long.MAX_VALUE),
      line(4, customerA, PostingDirection.CREDIT, Long.MAX_VALUE),
    )
    val entry = JournalEntry.create(journalDetails(), lines)
    assertThat(entry.postings).containsExactlyElementsOf(lines)
  }

  @Test
  fun `journal rejects all missing sides and unequal sides`() {
    val debit = line(1, cashId, PostingDirection.DEBIT, 10_000)
    val credit = line(2, customerA, PostingDirection.CREDIT, 9_000)
    for (lines in listOf(emptyList(), listOf(debit), listOf(credit))) {
      assertThat(assertThrows<LedgerValidationException> { JournalEntry.create(journalDetails(), lines) }.reason)
        .isEqualTo(LedgerValidationException.Reason.MISSING_SIDE)
    }
    assertThat(
      assertThrows<LedgerValidationException> {
        JournalEntry.create(journalDetails(), listOf(debit, credit))
      }.reason,
    ).isEqualTo(LedgerValidationException.Reason.UNBALANCED)
  }

  @Test
  fun `posting validation survives copies and journals reject mismatched currencies and duplicate lines`() {
    val debit = line(1, cashId, PostingDirection.DEBIT, 10)
    val credit = line(2, customerA, PostingDirection.CREDIT, 10)
    for (amount in listOf(Money.zero(Currency.EUR), -credit.amount)) {
      assertThat(assertThrows<LedgerValidationException> { credit.copy(amount = amount) }.reason)
        .isEqualTo(LedgerValidationException.Reason.INVALID_AMOUNT)
    }
    val yen = credit.copy(amount = Money.ofMinorUnits(10, Currency.JPY))
    assertThat(
      assertThrows<LedgerValidationException> {
        JournalEntry.create(journalDetails(), listOf(debit, yen))
      }.reason,
    ).isEqualTo(LedgerValidationException.Reason.CURRENCY_MISMATCH)
    assertThat(
      assertThrows<LedgerValidationException> {
        JournalEntry.create(journalDetails(), listOf(debit, credit.copy(lineNumber = 1)))
      }.reason,
    ).isEqualTo(LedgerValidationException.Reason.INVALID_LINE)
  }

  @Test
  fun `journal snapshots mutable input and exposes an unmodifiable list`() {
    val debit = line(1, cashId, PostingDirection.DEBIT, 100)
    val credit = line(2, customerA, PostingDirection.CREDIT, 100)
    val source = mutableListOf(credit, debit)
    val journal = JournalEntry.create(journalDetails(), source)
    source.clear()
    assertThrows<UnsupportedOperationException> { (journal.postings as MutableList<Posting>).clear() }
    assertThat(journal.postings).containsExactly(debit, credit)
  }
}
