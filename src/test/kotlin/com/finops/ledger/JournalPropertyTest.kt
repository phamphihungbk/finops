package com.finops.ledger

import com.finops.shared.Currency
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class JournalPropertyTest {
  @Test
  fun `balanced funding splits preserve assets equal liabilities and reject a perturbed credit`() {
    runBlocking {
      val amounts = Arb.long(1, Long.MAX_VALUE / 3)
      checkAll(amounts, amounts) { first, second ->
        val splits = mutableListOf(
          line(1, cashId, PostingDirection.DEBIT, first + second),
          line(2, customerA, PostingDirection.CREDIT, first),
          line(3, customerB, PostingDirection.CREDIT, second),
        )
        val accepted = JournalEntry.create(journalDetails(), splits)
        splits[2] = line(3, customerB, PostingDirection.CREDIT, second + 1)

        val liabilities = accepted.postings.filter { it.ledgerAccountId != cashId }
        assertThat(liabilities.map { it.amount.minorUnits }).containsExactly(first, second)
        assertThat(accepted.postings.single { it.ledgerAccountId == cashId }.amount.minorUnits)
          .isEqualTo(liabilities.sumOf { it.amount.minorUnits })
        assertThat(accepted.postings).allMatch { it.amount.isPositive && it.amount.currency == Currency.EUR }
        assertThat(assertThrows<LedgerValidationException> { JournalEntry.create(journalDetails(), splits) }.reason)
          .isEqualTo(LedgerValidationException.Reason.UNBALANCED)
      }
    }
  }

  @Test
  fun `funding then transfer and withdrawal conserve the derived accounting equation`() {
    runBlocking {
      val amounts = Arb.long(1, Long.MAX_VALUE / 3)
      checkAll(amounts, amounts, amounts) { retained, transferred, withdrawn ->
        val entries = listOf(
          JournalEntry.create(
            journalDetails(),
            listOf(
              line(1, cashId, PostingDirection.DEBIT, retained + transferred + withdrawn),
              line(2, customerA, PostingDirection.CREDIT, retained + transferred + withdrawn),
            ),
          ),
          JournalEntry.create(
            journalDetails(),
            listOf(
              line(1, customerA, PostingDirection.DEBIT, transferred),
              line(2, customerB, PostingDirection.CREDIT, transferred),
            ),
          ),
          JournalEntry.create(
            journalDetails(),
            listOf(
              line(1, customerA, PostingDirection.DEBIT, withdrawn),
              line(2, cashId, PostingDirection.CREDIT, withdrawn),
            ),
          ),
        )
        val totals = entries.flatMap { it.postings }.groupBy { it.ledgerAccountId }.mapValues { (id, postings) ->
          val normal = if (id == cashId) PostingDirection.DEBIT else PostingDirection.CREDIT
          postings.sumOf { if (it.direction == normal) it.amount.minorUnits else -it.amount.minorUnits }
        }
        assertThat(totals).containsExactlyInAnyOrderEntriesOf(
          mapOf(cashId to retained + transferred, customerA to retained, customerB to transferred),
        )
      }
    }
  }
}
