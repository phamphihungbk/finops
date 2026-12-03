package com.finops.transfer.invariants

import com.fasterxml.jackson.databind.ObjectMapper
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import javax.sql.DataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

internal class FinancialInvariantSchedulesTest : FinancialInvariantFixture() {
  @Autowired
  private lateinit var transactions: TransactionTemplate

  @Autowired
  private lateinit var manager: AbstractPlatformTransactionManager

  @Autowired
  private lateinit var dataSource: DataSource

  @Autowired
  private lateinit var jdbc: JdbcTemplate

  @Autowired
  private lateinit var json: ObjectMapper

  @Test
  fun `schedule failure preserves commands barriers outcomes and the original cause`() {
    val command = FinancialCommand.Fund(1, 10, 2)
    val schedule = Schedule("diagnostic-control", listOf(command))
    val original = AssertionError("Expected funding outcome")
    val failure = assertThrows<AssertionError> {
      schedule.verify {
        schedule.record("recipient account locked")
        schedule.record("funding outcome=REJECTED")
        throw original
      }
    }
    val message = failure.message.orEmpty()
    assertTrue(message.contains("schedule=diagnostic-control"))
    assertTrue(message.contains(command.toString()))
    assertTrue(message.contains("barriers=[recipient account locked, funding outcome=REJECTED]"))
    assertSame(original, failure.cause)
  }

  @Test
  fun `queued funding then spending leaves no funds for reversal`() {
    val history = history()
    val funding = FinancialCommand.Fund(1, 10, 2)
    val spending = FinancialCommand.Send(1, 2, 40, 2, 1)
    val reversal = FinancialCommand.Reverse(1, 1)
    val commands = listOf(funding, spending, reversal)
    val schedule = Schedule("fund-spend-reverse", commands)
    schedule.verify {
      history.step(FinancialCommand.Fund(0, 100, 1))
      history.step(FinancialCommand.Send(0, 1, 30, 1, 1))
      Executors.newFixedThreadPool(commands.size).use { workers ->
        val pending = checkNotNull(
          transactions.execute {
            jdbc.queryForObject(
              "select id from finops.account where id = ? for update",
              UUID::class.java,
              history.account(1).value,
            )
            schedule.record("recipient account locked")
            commands.mapIndexed { index, command ->
              val future = workers.submit<ObservedEffect> { history.submit(command) }
              awaitAccountWaiters(index + 1)
              schedule.record("$command waiting on account locks")
              future
            }
          },
        )
        schedule.record("recipient lock released")
        val results = pending.map { it.get(10, SECONDS).also { result -> schedule.record("result=${result.outcome}") } }
        assertEquals(listOf(POSTED, POSTED, "INSUFFICIENT_FUNDS"), results.map { it.outcome })
        commands.zip(results).forEach { (command, result) -> history.accept(command, result) }
        history.verify()
      }
    }
  }

  @Test
  fun `duplicate commits at the confirmed abort boundary and retry replays it`() {
    val command = FinancialCommand.Send(0, 2, 30, 2, 2)
    val schedule = Schedule("retry-duplicate", listOf(command, command))
    schedule.verify {
      val history = mixedHistory()
      val reference = history.identity("reference", command.reference)
      reader.jdbc.execute("create sequence finops.test_invariant_abort_once")
      try {
        withSealedTransferFault(
          reference,
          """
          if nextval('finops.test_invariant_abort_once') = 1 then
            raise exception 'test invariant confirmed abort' using errcode = '40001';
          end if;
          """.trimIndent(),
        ) { verifyDuplicateRace(history, command, schedule) }
      } finally {
        reader.jdbc.execute("drop sequence finops.test_invariant_abort_once")
      }
    }
  }

  private fun verifyDuplicateRace(history: InvariantHistory, command: FinancialCommand.Send, schedule: Schedule) {
    val before = reader.capture()
    val rolledBack = CountDownLatch(1)
    val duplicateReady = CountDownLatch(1)
    Executors.newSingleThreadExecutor().use { worker ->
      val winner = worker.submit<ObservedEffect> {
        check(rolledBack.await(10, SECONDS)) { "Original attempt never reached its rollback boundary" }
        history.submit(command)
      }
      val replay = withRetryObserver(
        beforeRetry = { xid ->
          assertRolledBack(xid, before)
          schedule.record("first attempt aborted and fully rolled back")
          rolledBack.countDown()
          check(duplicateReady.await(10, SECONDS)) { "Duplicate never reached commit" }
        },
        beforeDuplicateCommit = {
          schedule.record("duplicate holds account locks before commit")
          duplicateReady.countDown()
          awaitAccountWaiters(1)
          schedule.record("retry waits on the duplicate; duplicate released to commit")
        },
      ) { history.submit(command) }
      val committed = winner.get(10, SECONDS)
      schedule.record("duplicate outcome=${committed.outcome}; retry outcome=${replay.outcome}")
      assertEquals(POSTED, committed.outcome)
      assertEquals(REPLAYED, replay.outcome)
      assertSameReceipt(committed, replay)
      history.accept(command, committed)
      history.accept(command, replay)
      history.verify()
    }
  }

  private fun assertSameReceipt(committed: ObservedEffect, replay: ObservedEffect) {
    val original = checkNotNull(committed.response)
    val repeated = checkNotNull(replay.response)
    assertEquals(original.status, repeated.status)
    assertEquals(original.location, repeated.location)
    assertEquals(json.readTree(original.body), json.readTree(repeated.body))
  }

  private fun assertRolledBack(xid: String, before: InvariantSnapshot) {
    assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
    assertFalse(TransactionSynchronizationManager.hasResource(dataSource))
    assertEquals("aborted", reader.jdbc.queryForObject("select pg_xact_status(?::xid8)", String::class.java, xid))
    assertEquals(before, reader.capture(), "No financial effect before retry begins")
  }

  @Test
  fun `assembly failure and post seal abort preserve previous mixed history`() {
    val funding = FinancialCommand.Fund(2, 15, 2)
    val transfer = FinancialCommand.Send(0, 2, 30, 2, 2)
    val schedule = Schedule("write-faults", listOf(funding, transfer))
    schedule.verify {
      val history = mixedHistory()
      val reference = history.identity("fund", funding.reference)
      verifyAbortThenRetry(history, funding, schedule, "second posting during assembly") { action ->
        withFault(
          "ledger_posting",
          """
          create trigger test_invariant_fault before insert on finops.ledger_posting
            for each row execute function finops.test_invariant_fault();
          """.trimIndent(),
          """
          if new.line_number = 2 and exists (
            select 1 from finops.journal_entry
            where id = new.journal_entry_id and business_reference = '$reference' and not sealed
          ) and exists (
            select 1 from finops.ledger_posting where journal_entry_id = new.journal_entry_id and line_number = 1
          ) then
            raise exception 'test invariant assembly' using errcode = '23514';
          end if;
          return new;
          """.trimIndent(),
          action,
        )
      }
      verifyAbortThenRetry(history, transfer, schedule, "deferred commit after seal") { action ->
        withSealedTransferFault(
          history.identity("reference", transfer.reference),
          "raise exception 'test invariant after seal' using errcode = '23514';",
          action,
        )
      }
    }
  }

  private fun mixedHistory(): InvariantHistory = history().also {
    it.step(FinancialCommand.Fund(0, 100, 1))
    it.step(FinancialCommand.Send(0, 1, 20, 1, 1))
    it.step(FinancialCommand.Reverse(1, 1))
  }

  private fun verifyAbortThenRetry(
    history: InvariantHistory,
    command: FinancialCommand,
    schedule: Schedule,
    phase: String,
    fault: (() -> Unit) -> Unit,
  ) {
    val before = reader.capture()
    fault {
      schedule.record("$phase: fault armed")
      val failure = assertThrows<RuntimeException> { history.submit(command) }
      val cause = generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLException>().last()
      schedule.record("$phase: SQLSTATE ${cause.sqlState}, ${cause.message}")
      assertEquals("23514", cause.sqlState)
      check(cause.message.orEmpty().contains("test invariant"))
      assertEquals(before, reader.capture(), "$phase: committed state after rollback")
      schedule.record("$phase: rollback observed")
    }
    val result = history.step(command)
    schedule.record("$phase: eligible retry=$result")
    assertEquals(POSTED, result)
  }

  private fun awaitAccountWaiters(expected: Int) {
    val deadline = System.nanoTime() + SECONDS.toNanos(8)
    while (System.nanoTime() < deadline) {
      val waiting = reader.jdbc.queryForObject(
        """
        select count(*) from pg_stat_activity
        where datname = current_database()
          and query like '%finops%account%' and cardinality(pg_blocking_pids(pid)) > 0
        """.trimIndent(),
        Int::class.java,
      )
      if (waiting == expected) return
      Thread.sleep(10)
    }
    error("Expected $expected PostgreSQL account lock waiters")
  }

  private fun <T> withRetryObserver(
    beforeRetry: (String) -> Unit,
    beforeDuplicateCommit: () -> Unit,
    action: () -> T,
  ): T {
    val owner = Thread.currentThread()
    val listeners = manager.transactionExecutionListeners.toList()
    var previousXid: String? = null
    manager.setTransactionExecutionListeners(
      listeners + object : TransactionExecutionListener {
        private fun observes(transaction: TransactionExecution): Boolean =
          Thread.currentThread() == owner && transaction.transactionName == "internal-transfer"

        override fun beforeBegin(transaction: TransactionExecution) {
          if (observes(transaction)) previousXid?.let(beforeRetry)
        }

        override fun afterBegin(transaction: TransactionExecution, failure: Throwable?) {
          if (observes(transaction) && failure == null) {
            previousXid = jdbc.queryForObject("select pg_current_xact_id()::text", String::class.java)
          }
        }

        override fun beforeCommit(transaction: TransactionExecution) {
          if (Thread.currentThread() != owner && transaction.transactionName == "internal-transfer") {
            beforeDuplicateCommit()
          }
        }
      },
    )
    return try {
      action()
    } finally {
      manager.setTransactionExecutionListeners(listeners)
    }
  }

  private fun withSealedTransferFault(reference: UUID, fault: String, action: () -> Unit) = withFault(
    "transfer",
    """
    create constraint trigger test_invariant_fault after insert on finops.transfer
      deferrable initially deferred for each row execute function finops.test_invariant_fault();
    """.trimIndent(),
    """
    if new.business_reference = '$reference' and exists (
      select 1 from finops.journal_entry where id = new.journal_entry_id and sealed
    ) then
      $fault
    end if;
    return null;
    """.trimIndent(),
    action,
  )

  private fun withFault(table: String, trigger: String, functionBody: String, action: () -> Unit) {
    reader.jdbc.execute(
      """
      create function finops.test_invariant_fault() returns trigger language plpgsql as $$
      begin
        $functionBody
      end;
      $$;
      $trigger
      """.trimIndent(),
    )
    try {
      action()
    } finally {
      reader.jdbc.execute(
        "drop trigger test_invariant_fault on finops.$table; drop function finops.test_invariant_fault()",
      )
    }
  }

  private class Schedule(private val name: String, private val commands: List<FinancialCommand>) {
    private val barriers = ConcurrentLinkedQueue<String>()

    fun record(event: String) {
      barriers += event
    }

    fun verify(action: () -> Unit) {
      try {
        action()
      } catch (failure: Exception) {
        throw AssertionError(diagnostic(), failure)
      } catch (failure: AssertionError) {
        throw AssertionError(diagnostic(), failure)
      }
    }

    private fun diagnostic(): String = "schedule=$name commands=$commands barriers=$barriers"
  }
}
