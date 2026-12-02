package com.finops.ledger.internal

import com.finops.PostgresTestConfiguration
import com.finops.account.internal.AccountService
import com.finops.ledger.FundingResult
import com.finops.ledger.JournalEntry
import com.finops.ledger.JournalEntryId
import com.finops.ledger.LedgerService
import com.finops.shared.Currency
import com.finops.shared.Money
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class)
internal class LedgerDatabaseIntegrationTest @Autowired constructor(
  private val accounts: AccountService,
  private val ledger: LedgerService,
  private val jdbc: JdbcTemplate,
  private val transactions: TransactionTemplate,
) {
  @Test
  fun `raw SQL cannot commit an unsealed or presealed journal`() {
    val unsealed = UUID.randomUUID()
    assertThatThrownBy {
      transactions.executeWithoutResult { stage(unsealed) }
    }.hasStackTraceContaining("An unsealed journal cannot commit")
    assertThatThrownBy { stage(UUID.randomUUID(), sealed = true) }
      .hasStackTraceContaining("A journal must be assembled before sealing")
    assertThat(ledger.findJournal(JournalEntryId(unsealed))).isNull()
    assertThat(
      jdbc.queryForObject(
        "select count(*) from finops.journal_entry where id = ?",
        Int::class.javaObjectType,
        unsealed,
      ),
    ).isZero()
  }

  @Test
  fun `database rejects missing sides unequal totals and wrong funding directions`() {
    val fixture = fundedJournal()
    val cash = fixture.postings.first().ledgerAccountId.value
    val liability = fixture.postings.last().ledgerAccountId.value
    for ((credit, message) in listOf(
      null to "Journal has missing or unbalanced sides",
      90L to "Journal has missing or unbalanced sides",
      100L to "Invalid simulated funding account direction",
    )) {
      assertThatThrownBy {
        transactions.executeWithoutResult {
          val entry = UUID.randomUUID()
          stage(entry)
          insertLine(entry, 1, cash, "DEBIT", 100)
          if (credit != null) {
            insertLine(entry, 2, if (credit == 100L) cash else liability, "CREDIT", credit)
          }
          seal(entry)
        }
      }.hasStackTraceContaining(message)
    }
  }

  @Test
  fun `relational constraints reject invalid amounts and missing or wrong currency accounts`() {
    val cash = fundedJournal().postings.first().ledgerAccountId.value
    for ((target, amount, code) in listOf(
      Triple(cash, 0L, "EUR"),
      Triple(cash, -1L, "EUR"),
      Triple(UUID.randomUUID(), 1L, "EUR"),
      Triple(cash, 1L, "JPY"),
    )) {
      assertThatThrownBy {
        transactions.executeWithoutResult {
          val entry = UUID.randomUUID()
          stage(entry, currency = code)
          insertLine(entry, 1, target, "DEBIT", amount, currency = code)
        }
      }.hasStackTraceContaining(if (amount > 0) "ledger_posting_account_currency_fk" else "amount_minor_check")
    }
    assertThatThrownBy {
      transactions.executeWithoutResult {
        val entry = UUID.randomUUID()
        stage(entry, currency = "JPY")
        insertLine(entry, 1, cash, "DEBIT", 1, currency = "EUR")
      }
    }.hasStackTraceContaining("ledger_posting_journal_currency_fk")
  }

  @Test
  fun `balanced wide journal rolls back when its projected balance exceeds Money bounds`() {
    val fixture = fundedJournal()
    val cash = fixture.postings.first().ledgerAccountId.value
    val liability = fixture.postings.last().ledgerAccountId.value
    val entry = UUID.randomUUID()
    val before = jdbc.queryForList("select * from finops.ledger_account_balance order by ledger_account_id")
    assertThatThrownBy {
      transactions.executeWithoutResult {
        stage(entry)
        insertLine(entry, 1, cash, "DEBIT", Long.MAX_VALUE)
        insertLine(entry, 2, cash, "DEBIT", Long.MAX_VALUE)
        insertLine(entry, 3, liability, "CREDIT", Long.MAX_VALUE)
        insertLine(entry, 4, liability, "CREDIT", Long.MAX_VALUE)
        seal(entry)
      }
    }.hasStackTraceContaining("Booked balance exceeds the Money range")
    assertThat(ledger.findJournal(JournalEntryId(entry))).isNull()
    assertThat(jdbc.queryForList("select * from finops.ledger_account_balance order by ledger_account_id"))
      .isEqualTo(before)
  }

  @Test
  fun `ordinary SQL cannot rewrite append delete or truncate sealed history`() {
    val posted = fundedJournal()
    val id = posted.details.id.value
    val liability = posted.postings.last().ledgerAccountId.value
    val statements = listOf(
      "update finops.journal_entry set sealed = false where id = '$id'",
      "delete from finops.journal_entry where id = '$id'",
      "update finops.ledger_posting set amount_minor = 1 where journal_entry_id = '$id'",
      "delete from finops.ledger_posting where journal_entry_id = '$id'",
      "update finops.ledger_account set created_at = now() where id = '$liability'",
      "truncate finops.ledger_posting",
    )
    for ((index, sql) in statements.withIndex()) {
      val expected = if (index == 0) "Only the initial journal seal is mutable" else "Ledger history is append-only"
      assertThatThrownBy { jdbc.execute(sql) }.hasStackTraceContaining(expected)
    }
    assertThatThrownBy { insertLine(id, 3, liability, "CREDIT", 1) }
      .hasStackTraceContaining("Cannot append to a sealed journal")
    assertThat(ledger.findJournal(posted.details.id)?.postings).containsExactlyElementsOf(posted.postings)
  }

  @Test
  fun `least privilege runtime can fund but cannot edit history or change triggers`() {
    val owner = accounts.activeAccount()
    val role = "finops_ledger_test_runtime"
    jdbc.execute("create role $role nologin")
    try {
      jdbc.execute(runtimeGrants(role))
      val posted = transactions.execute {
        jdbc.execute("set local role $role")
        val result = ledger.fund(owner, Money.of("1", Currency.EUR), UUID.randomUUID())
        assertThat(jdbc.queryForList("select booked_minor from finops.ledger_account_balance")).isNotEmpty()
        result
      } as FundingResult.Posted
      assertThat(ledger.findJournal(posted.journalId)?.postings).hasSize(2)
      for (sql in listOf(
        "update finops.ledger_posting set amount_minor = 1",
        "update finops.ledger_account_balance set booked_minor = 1",
        "delete from finops.ledger_account_balance",
        "delete from finops.journal_entry",
        "truncate finops.ledger_posting",
        "alter table finops.journal_entry disable trigger journal_guard",
      )) {
        val failure = assertThrows<DataAccessException> {
          transactions.executeWithoutResult {
            jdbc.execute("set local role $role")
            jdbc.execute(sql)
          }
        }
        val state = generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLException>().first().sqlState
        assertThat(state).isEqualTo("42501")
      }
    } finally {
      jdbc.execute("drop owned by $role")
      jdbc.execute("drop role $role")
    }
  }

  @Test
  fun `a competing connection cannot see or append to a journal in assembly`() {
    val fixture = fundedJournal()
    val cash = fixture.postings.first().ledgerAccountId.value
    val liability = fixture.postings.last().ledgerAccountId.value
    val entry = UUID.randomUUID()
    Executors.newSingleThreadExecutor().use { worker ->
      transactions.executeWithoutResult {
        stage(entry)
        insertLine(entry, 1, cash, "DEBIT", 1)
        val invisible = worker.submit<Boolean> { ledger.findJournal(JournalEntryId(entry)) == null }
        assertThat(invisible.get(5, TimeUnit.SECONDS)).isTrue()
        val rejected = worker.submit<Throwable> {
          assertThrows<DataAccessException> { insertLine(entry, 3, liability, "CREDIT", 1) }
        }
        assertThat(rejected.get(5, TimeUnit.SECONDS)).hasStackTraceContaining("Journal does not exist")
        insertLine(entry, 2, liability, "CREDIT", 1)
        seal(entry)
      }
    }
    assertThat(ledger.findJournal(JournalEntryId(entry))?.postings).hasSize(2)
  }

  @Test
  fun `projection groups zero net lines and protects customer balances from overdraft`() {
    val fixture = fundedJournal()
    val cash = fixture.postings.first().ledgerAccountId.value
    val liability = fixture.postings.last().ledgerAccountId.value
    val snapshot = "select * from finops.ledger_account_balance order by ledger_account_id"
    val before = jdbc.queryForList(snapshot)
    transactions.executeWithoutResult { tx ->
      // Isolated fixture for future debit paths. Roll back the trigger change and fixture together.
      jdbc.execute("alter table finops.journal_entry disable trigger journal_guard")
      val entry = UUID.randomUUID()
      stage(entry)
      insertLine(entry, 1, liability, "DEBIT", 1)
      insertLine(entry, 2, liability, "CREDIT", 1)
      seal(entry)
      assertThat(jdbc.queryForList(snapshot)).isEqualTo(before)
      tx.setRollbackOnly()
    }
    assertThatThrownBy {
      transactions.executeWithoutResult {
        jdbc.execute("alter table finops.journal_entry disable trigger journal_guard")
        val entry = UUID.randomUUID()
        stage(entry)
        insertLine(entry, 1, liability, "DEBIT", 101)
        insertLine(entry, 2, cash, "CREDIT", 101)
        seal(entry)
      }
    }.hasStackTraceContaining("Customer booked balance cannot be negative")
    assertThat(jdbc.queryForList(snapshot)).isEqualTo(before)
    assertThat(
      jdbc.queryForObject(
        "select finops.checked_booked_minor(-1, 'SIMULATED_CASH')",
        Long::class.javaObjectType,
      ),
    ).isEqualTo(-1L)
  }

  private fun runtimeGrants(role: String) = Files.readString(Path.of("scripts/grant-ledger-runtime.sql"))
    .lineSequence()
    .filterNot { it.startsWith("\\") }
    .joinToString("\n")
    .replace(":\"runtime_role\"", role)

  private fun fundedJournal(): JournalEntry {
    val posted = ledger.fund(accounts.activeAccount(), Money.of("1", Currency.EUR), UUID.randomUUID())
    return requireNotNull(ledger.findJournal((posted as FundingResult.Posted).journalId))
  }

  private fun stage(id: UUID, currency: String = "EUR", sealed: Boolean = false) {
    jdbc.update(
      """
      insert into finops.journal_entry
        (id, source_type, business_reference, currency, effective_at, recorded_at, sealed)
      values (?, 'SIMULATED_FUNDING', ?, ?, now(), now(), ?)
      """.trimIndent(),
      id,
      UUID.randomUUID(),
      currency,
      sealed,
    )
  }

  @Suppress("LongParameterList") // Keep raw SQL constraint test inputs explicit.
  private fun insertLine(id: UUID, line: Int, account: UUID, side: String, amount: Long, currency: String = "EUR") {
    jdbc.update(
      """
      insert into finops.ledger_posting
        (journal_entry_id, line_number, ledger_account_id, currency, direction, amount_minor)
      values (?, ?, ?, ?, ?, ?)
      """.trimIndent(),
      id,
      line,
      account,
      currency,
      side,
      amount,
    )
  }

  private fun seal(id: UUID) {
    jdbc.update("update finops.journal_entry set sealed = true where id = ?", id)
  }
}
