package com.finops.transfer.invariants

import java.math.BigInteger
import java.util.UUID
import javax.sql.DataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

internal typealias Row = Map<String, Any?>

internal fun Row.id(column: String = "id"): UUID = getValue(column) as UUID

internal fun Row.units(column: String): BigInteger = (getValue(column) as Long).toBigInteger()

internal class SnapshotReader(source: DataSource) {
  val jdbc = JdbcTemplate(source)
  private val transaction = TransactionTemplate(DataSourceTransactionManager(source)).apply {
    isReadOnly = true
    isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
  }

  fun capture(): InvariantSnapshot = checkNotNull(
    transaction.execute {
      InvariantSnapshot(
        rows("ledger_account", "id"),
        rows("ledger_account_balance", "ledger_account_id"),
        rows("journal_entry", "id"),
        rows("ledger_posting", "journal_entry_id, line_number"),
        rows("transfer", "id"),
        rows("transfer_reversal", "id"),
        rows("outbox_event", "event_id"),
      )
    },
  )

  private fun rows(table: String, order: String): List<Row> =
    jdbc.queryForList("select * from finops.$table order by $order")
}

internal data class InvariantSnapshot(
  val accounts: List<Row>,
  val projections: List<Row>,
  val journals: List<Row>,
  val postings: List<Row>,
  val transfers: List<Row>,
  val reversals: List<Row>,
  val events: List<Row>,
) {
  fun ledgerAccount(customer: UUID?): UUID? = accounts.singleOrNull { it["customer_account_id"] == customer }?.id()

  fun projection(ledgerAccount: UUID): BigInteger =
    projections.single { it.id("ledger_account_id") == ledgerAccount }.units("booked_minor")

  fun verifyRawPostings() {
    val accountsById = accounts.associateBy { it.id() }
    val rawTotals = accountsById.mapValues { BigInteger.ZERO }.toMutableMap()
    val postingsByJournal = postings.groupBy { it.id("journal_entry_id") }
    assertEquals(journals.map { it.id() }.toSet(), postingsByJournal.keys, "Committed journals and postings")
    for (journal in journals) {
      val lines = postingsByJournal.getValue(journal.id())
      verifyJournal(journal, lines)
      for (line in lines) {
        val account = accountsById.getValue(line.id("ledger_account_id"))
        assertEquals(account["currency"], line["currency"], "Posting account currency")
        val normal = if (account["purpose"] == "SIMULATED_CASH") "DEBIT" else "CREDIT"
        val amount = line.units("amount_minor")
        val delta = if (line["direction"] == normal) amount else -amount
        rawTotals[account.id()] = rawTotals.getValue(account.id()) + delta
      }
    }
    val stored = projections.associate { it.id("ledger_account_id") to it.units("booked_minor") }
    assertEquals(rawTotals, stored, "Raw sealed postings versus all stored projections")
    accounts.filter { it["customer_account_id"] != null }.forEach {
      assertTrue(stored.getValue(it.id()).signum() >= 0, "Negative deposit balance for ${it.id()}")
    }
  }

  private fun verifyJournal(journal: Row, lines: List<Row>) {
    assertEquals(true, journal["sealed"], "Journal ${journal.id()} must be sealed")
    assertTrue(lines.all { it.units("amount_minor").signum() > 0 }, "Positive posting amounts")
    val byCurrency = lines.groupBy { it["currency"] }
    assertEquals(setOf(journal["currency"]), byCurrency.keys, "Journal currency")
    for ((currency, postings) in byCurrency) {
      val totals = postings.groupBy { it["direction"] }.mapValues { (_, rows) ->
        rows.fold(BigInteger.ZERO) { sum, row -> sum + row.units("amount_minor") }
      }
      assertEquals(setOf("DEBIT", "CREDIT"), totals.keys, "Both journal sides in $currency")
      assertEquals(totals["DEBIT"], totals["CREDIT"], "Balanced journal in $currency")
    }
  }

  fun assertHistoryPreserved(previous: InvariantSnapshot) {
    for ((existing, current) in listOf(
      previous.accounts to accounts,
      previous.journals to journals,
      previous.postings to postings,
      previous.transfers to transfers,
      previous.reversals to reversals,
      previous.events to events,
    )) {
      assertTrue(current.toHashSet().containsAll(existing), "Earlier financial history was changed")
    }
  }
}
