package com.finops.transfer.invariants

import com.finops.PostgresTestConfiguration
import com.finops.account.internal.AccountService
import com.finops.ledger.LedgerService
import com.finops.transfer.TransferReversalIntegrationTest.ClockConfiguration
import com.finops.transfer.TransferReversalIntegrationTest.ControlledReversalClock
import com.finops.transfer.TransferService
import com.finops.transfer.internal.TransferReversalService
import io.kotest.common.ExperimentalKotest
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.ActiveProfiles

@SpringBootTest(properties = ["spring.datasource.hikari.maximum-pool-size=5"])
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class, ClockConfiguration::class)
internal abstract class FinancialInvariantFixture {
  @Autowired
  protected lateinit var accounts: AccountService

  @Autowired
  private lateinit var ledger: LedgerService

  @Autowired
  private lateinit var transfers: TransferService

  @Autowired
  private lateinit var reversals: TransferReversalService

  @Autowired
  protected lateinit var clock: ControlledReversalClock

  @Autowired
  private lateinit var connection: JdbcConnectionDetails

  protected val reader: SnapshotReader by lazy {
    SnapshotReader(DriverManagerDataSource(connection.jdbcUrl, connection.username, connection.password))
  }

  protected fun history(): InvariantHistory = InvariantHistory(accounts, ledger, transfers, reversals, clock, reader)
}

@OptIn(ExperimentalKotest::class)
internal class FinancialInvariantIntegrationTest : FinancialInvariantFixture() {
  @Test
  fun `seeded mixed histories preserve verified financial state after each command`() {
    runBlocking {
      for (seed in listOf(381L, 382L, 383L)) {
        checkAll(PropTestConfig(seed = seed, iterations = 2), Arb.list(Arb.int(0..999), 6..10)) { tokens ->
          val history = history()
          val commands = requiredOutcomes() + generatedTail(tokens)
          val outcomes = commands.mapIndexed { index, command ->
            trace(seed, commands, index) { history.step(command) }
          }
          assertTrue(
            outcomes.containsAll(
              listOf(
                POSTED, REPLAYED, "INSUFFICIENT_FUNDS", "DUPLICATE_REFERENCE", "CONFLICTING_REFERENCE",
                "IDEMPOTENCY_KEY_MISMATCH", "ALREADY_REVERSED", "REVERSAL_EXPIRED", "TRANSFER_NOT_FOUND",
              ),
            ),
            "Seed $seed did not exercise the required outcome set. Trace $commands. Outcomes $outcomes",
          )
        }
      }
    }
  }

  @Test
  fun `shrunk examples start from fresh data and report their command trace`() {
    val seed = 384L
    val examples = mutableListOf<List<Int>>()
    val error = assertThrows<AssertionError> {
      runBlocking {
        checkAll(PropTestConfig(seed = seed, iterations = 1), Arb.list(Arb.int(10..50), 2..4)) { amounts ->
          val fresh = history()
          val commands = amounts.mapIndexed { index, amount -> FinancialCommand.Fund(0, amount.toLong(), index) }
          assertEquals(POSTED, fresh.step(commands.first()))
          examples += amounts
          trace(seed, commands, 0) { throw AssertionError("Negative control for shrink diagnostics") }
        }
      }
    }
    val initial = examples.first()
    assertTrue(
      examples.drop(1).any { it.size < initial.size || it.sum() < initial.sum() },
      "Kotest should try a reduced trace with a fresh fixture",
    )
    assertTrue(error.stackTraceToString().contains("seed=$seed step=0 trace="))
  }

  @Test
  fun `independent checks detect projection drift and a balanced but incorrect effect`() {
    val history = history()
    history.step(FinancialCommand.Fund(0, 100, 1))
    val state = reader.capture()
    val customer = checkNotNull(state.ledgerAccount(history.account(0).value))
    val cash = checkNotNull(state.ledgerAccount(null))
    val reference = history.identity("fund", 1)
    val journal = state.journals.single { it["business_reference"] == reference }.id()
    val drift = state.copy(projections = state.projections.map { adjustProjection(it, setOf(customer)) })
    assertThrows<AssertionError> { drift.verifyRawPostings() }
    val incorrect = state.copy(
      postings = state.postings.map {
        if (it.id("journal_entry_id") == journal) it + ("amount_minor" to 99L) else it
      },
      projections = state.projections.map { adjustProjection(it, setOf(customer, cash)) },
    )
    incorrect.verifyRawPostings()
    assertThrows<AssertionError> { history.verifyCommandModel(incorrect) }
    val surplus = state.copy(journals = state.journals + state.journals.single { it.id() == journal })
    val count = assertThrows<AssertionError> { history.verifyCommandModel(surplus) }
    assertTrue(count.message.orEmpty().contains("One journal per effect"))
  }

  private fun adjustProjection(row: Row, affected: Set<java.util.UUID>): Row =
    if (row.id("ledger_account_id") in affected) {
      row + ("booked_minor" to row.units("booked_minor").longValueExact() - 1L)
    } else {
      row
    }

  private fun requiredOutcomes(): List<FinancialCommand> {
    val funding = FinancialCommand.Fund(0, 100, 1)
    val original = FinancialCommand.Send(0, 1, 30, 1, 1)
    val reverse = FinancialCommand.Reverse(1, 1)
    val retry = FinancialCommand.Send(1, 0, 1, 3, 5)
    return listOf(
      funding,
      funding,
      original,
      original,
      original.copy(amount = 31),
      original.copy(key = 2),
      FinancialCommand.Send(1, 2, 30, 2, 1),
      reverse,
      FinancialCommand.Fund(1, 30, 2),
      reverse,
      reverse,
      reverse.copy(reason = "Changed reason"),
      reverse.copy(key = 2),
      FinancialCommand.Reverse(2, 3, REVERSAL_DEADLINE_DAYS),
      FinancialCommand.Reverse(90, 4),
      retry,
      FinancialCommand.Fund(1, 1, 3),
      retry,
      retry,
    )
  }

  private fun generatedTail(tokens: List<Int>): List<FinancialCommand> {
    var lastTransfer = 2
    return tokens.mapIndexed { index, value ->
      val customer = (value / 3) % CUSTOMER_COUNT
      val amount = (value % 75 + 1).toLong()
      val handle = 100 + index
      when (value % 3) {
        0 -> FinancialCommand.Fund(customer, amount, handle)
        1 -> FinancialCommand.Send(customer, (customer + 1) % CUSTOMER_COUNT, amount, handle, handle)
          .also { lastTransfer = handle }
        else -> FinancialCommand.Reverse(lastTransfer, handle, if (value % 2 == 0) 0 else REVERSAL_DEADLINE_DAYS)
      }
    }
  }

  private fun <T> trace(seed: Long, commands: List<FinancialCommand>, step: Int, action: () -> T): T = try {
    action()
  } catch (failure: Exception) {
    throw AssertionError("seed=$seed step=$step trace=$commands", failure)
  } catch (failure: AssertionError) {
    throw AssertionError("seed=$seed step=$step trace=$commands", failure)
  }
}
