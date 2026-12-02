package com.finops.transfer

import com.finops.PostgresTestConfiguration
import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.account.internal.AccountAction
import com.finops.account.internal.AccountService
import com.finops.ledger.FundingResult
import com.finops.ledger.LedgerService
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.TransferResult.Rejection
import com.finops.transfer.internal.TransferTransaction
import com.finops.transfer.internal.sqlState
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class)
internal class TransferRetryIntegrationTest @Autowired constructor(
  private val accounts: AccountService,
  private val ledger: LedgerService,
  private val transfers: TransferService,
  private val jdbc: JdbcTemplate,
  private val dataSource: DataSource,
  private val manager: AbstractPlatformTransactionManager,
) {
  private val actor = CustomerId(UUID.randomUUID())

  @Test
  fun `both retries see an aborted transaction and clean JDBC state before opening the next attempt`() {
    val request = command()
    val boundaries = mutableListOf<String>()
    withCommitAbort(request, "40001", count = 2) {
      dataSource.connection.use { connection ->
        val observer = JdbcTemplate(SingleConnectionDataSource(connection, true))
        observeAttempts(beforeRetry = { prior ->
          assertThat(observer.state(prior)).isEqualTo("aborted")
          assertUnchanged(request, observer)
          boundaries += prior
        }) { attempts ->
          assertThat(transfers.execute(actor, request)).isInstanceOf(TransferResult.Completed::class.java)
          assertThat(attempts).hasSize(3).doesNotHaveDuplicates()
          assertThat(boundaries).containsExactlyElementsOf(attempts.dropLast(1))
          assertThat(attempts.map { observer.state(it) }).containsExactly("aborted", "aborted", "committed")
        }
      }
    }
    assertCompleted(request)
  }

  @Test
  fun `retry checks current account status after rollback`() {
    val request = command()
    withCommitAbort(request, "40001", count = 1) {
      observeAttempts(beforeRetry = {
        assertUnchanged(request, jdbc)
        accounts.transition(request.destination, AccountAction.BLOCK)
      }) { attempts ->
        assertThat(transfers.execute(actor, request)).isEqualTo(Rejection.DESTINATION_UNAVAILABLE)
        assertThat(attempts.map { jdbc.state(it) }).containsExactly("aborted", "committed")
      }
    }
    assertUnchanged(request, jdbc)
  }

  @Test
  fun `another submission can claim a reference released by the aborted attempt`() {
    val request = command()
    withCommitAbort(request, "40001", count = 1) {
      Executors.newSingleThreadExecutor().use { worker ->
        observeAttempts(beforeRetry = {
          val competitor = worker.submit<TransferResult> { transfers.execute(actor, request) }
          assertThat(competitor.get(10, TimeUnit.SECONDS)).isInstanceOf(TransferResult.Completed::class.java)
        }) { attempts ->
          assertThat(transfers.execute(actor, request)).isEqualTo(Rejection.DUPLICATE_REFERENCE)
          assertThat(attempts.map { jdbc.state(it) }).containsExactly("aborted", "committed")
        }
      }
    }
    assertCompleted(request)
  }

  @Test
  fun `three retryable aborts exhaust the budget and leave no financial effects`() {
    val request = command()
    withCommitAbort(request, "40001", count = 3) {
      observeAttempts { attempts ->
        val failure = catchThrowable { transfers.execute(actor, request) }
        assertThat(failure?.sqlState()).isEqualTo("40001")
        assertThat(attempts).hasSize(3).doesNotHaveDuplicates()
        assertThat(attempts.map { jdbc.state(it) }).containsOnly("aborted")
      }
    }
    assertUnchanged(request, jdbc)
  }

  @Test
  fun `lock timeout and integrity SQL states exit after one attempt`() {
    val request = command()
    for (state in listOf("55P03", "23514")) {
      withCommitAbort(request, state, count = 1) {
        observeAttempts { attempts ->
          assertThat(catchThrowable { transfers.execute(actor, request) }?.sqlState()).isEqualTo(state)
          assertThat(attempts.map { jdbc.state(it) }).containsExactly("aborted")
        }
      }
      assertUnchanged(request, jdbc)
    }
  }

  @Test
  fun `a connection class failure during commit is surfaced without retry`() {
    val request = command()
    withCommitAbort(request, "08006", count = 1) {
      observeAttempts { attempts ->
        // The pool may discard the connection and Spring can surface the rollback exception.
        assertThat(catchThrowable { transfers.execute(actor, request) }).isNotNull()
        assertThat(attempts.map { jdbc.state(it) }).containsExactly("aborted")
      }
    }
    assertUnchanged(request, jdbc)
  }

  @Test
  fun `interruption stops after rollback preserves the failure and restores the interrupt flag`() {
    val interrupted = InterruptedException("Test interruption")
    val transaction = TransferTransaction(manager) { throw interrupted }
    var runs = 0
    try {
      val failure = catchThrowable {
        transaction.execute {
          runs++
          jdbc.execute("do \$\$ begin raise exception 'Test abort' using errcode = '40001'; end; \$\$")
        }
      }
      assertThat(failure?.sqlState()).isEqualTo("40001")
      assertThat(failure?.suppressed).containsExactly(interrupted)
      assertThat(runs).isEqualTo(1)
      assertThat(Thread.currentThread().isInterrupted).isTrue()
      assertThat(TransactionSynchronizationManager.hasResource(dataSource)).isFalse()
    } finally {
      Thread.interrupted()
    }
  }

  @Test
  fun `a retryable SQL state from a post commit callback cannot retry a committed transaction`() {
    val failure = DataAccessResourceFailureException("After commit", SQLException("Test failure", "40001"))
    val transaction = TransferTransaction(manager) { error("A committed transaction must never retry") }
    val actual = catchThrowable {
      transaction.execute {
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
          override fun afterCommit(): Unit = throw failure
        })
      }
    }
    assertThat(actual).isSameAs(failure)
  }

  @Test
  fun `a real two session deadlock aborts the transfer and retry commits one effect`() {
    val request = command()
    val lock = UUID.randomUUID().leastSignificantBits
    withDeferredTrigger(request, "perform pg_advisory_xact_lock($lock);") {
      Executors.newSingleThreadExecutor().use { worker ->
        val holdLock = TransactionTemplate(manager)
        val pending = checkNotNull(
          holdLock.execute {
            jdbc.execute("set local deadlock_timeout = '10s'")
            jdbc.execute("set local statement_timeout = '15s'")
            jdbc.execute("select pg_advisory_xact_lock($lock)")
            val blocker = checkNotNull(jdbc.queryForObject("select pg_backend_pid()", Int::class.java))
            val result = worker.submit<TransferResult> { transferThroughDeadlock(request) }
            awaitBlocked(blocker)
            jdbc.queryForList("select id from finops.account where id = ? for update", request.source.value)
            result
          },
        )
        assertThat(pending.get(15, TimeUnit.SECONDS))
          .isInstanceOf(TransferResult.Completed::class.java)
      }
    }
    assertCompleted(request)
  }

  private fun transferThroughDeadlock(request: TransferCommand): TransferResult {
    lateinit var result: TransferResult
    observeAttempts(afterBegin = {
      jdbc.execute("set local deadlock_timeout = '2s'")
      jdbc.execute("set local statement_timeout = '15s'")
    }) { attempts ->
      result = transfers.execute(actor, request)
      assertThat(attempts).hasSize(2).doesNotHaveDuplicates()
      assertThat(attempts.map { jdbc.state(it) }).containsExactly("aborted", "committed")
    }
    return result
  }

  private fun awaitBlocked(blocker: Int) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
    dataSource.connection.use { connection ->
      val observer = JdbcTemplate(SingleConnectionDataSource(connection, true))
      while (System.nanoTime() < deadline) {
        val blocked = observer.queryForObject(
          "select exists (select 1 from pg_stat_activity where ? = any(pg_blocking_pids(pid)))",
          Boolean::class.java,
          blocker,
        )
        if (blocked == true) return
        Thread.sleep(10)
      }
    }
    error("Transfer did not wait for the test advisory lock")
  }

  private fun observeAttempts(
    beforeRetry: (String) -> Unit = {},
    afterBegin: () -> Unit = {},
    action: (List<String>) -> Unit,
  ) {
    val owner = Thread.currentThread()
    val ids = mutableListOf<String>()
    val listeners = manager.transactionExecutionListeners.toList()
    val listener = object : TransactionExecutionListener {
      private fun observes(tx: TransactionExecution): Boolean =
        Thread.currentThread() == owner && tx.transactionName == "internal-transfer"

      override fun beforeBegin(transaction: TransactionExecution) {
        if (observes(transaction) && ids.isNotEmpty()) {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
          assertThat(TransactionSynchronizationManager.hasResource(dataSource)).isFalse()
          beforeRetry(ids.last())
        }
      }

      override fun afterBegin(transaction: TransactionExecution, failure: Throwable?) {
        if (observes(transaction) && failure == null) {
          ids += checkNotNull(jdbc.queryForObject("select pg_current_xact_id()::text", String::class.java))
          afterBegin()
        }
      }
    }
    manager.setTransactionExecutionListeners(listeners + listener)
    try {
      action(ids)
    } finally {
      manager.setTransactionExecutionListeners(listeners)
    }
  }

  private fun JdbcTemplate.state(xid: String): String? =
    queryForObject("select pg_xact_status(?::xid8)", String::class.java, xid)

  private fun command(): TransferCommand {
    val source = activeAccount()
    val destination = activeAccount()
    assertThat(ledger.fund(source, Money.of("100", Currency.EUR), UUID.randomUUID()))
      .isInstanceOf(FundingResult.Posted::class.java)
    return TransferCommand(source, destination, Money.of("30", Currency.EUR), UUID.randomUUID())
  }

  private fun activeAccount(): AccountId = accounts.open(actor, Currency.EUR).id.also {
    accounts.transition(it, AccountAction.ACTIVATE)
  }

  private fun assertUnchanged(request: TransferCommand, observer: JdbcTemplate) {
    assertThat(observer.booked(request.source)).isEqualTo(10_000)
    assertThat(observer.booked(request.destination)).isNull()
    assertThat(observer.transferCount(request.reference)).isZero()
    assertThat(
      observer.queryForObject(
        """
      select count(*) from finops.journal_entry j
      join finops.ledger_posting p on p.journal_entry_id = j.id
      join finops.ledger_account a on a.id = p.ledger_account_id
      where j.source_type = 'INTERNAL_TRANSFER' and a.customer_account_id = ?
        """.trimIndent(),
        Int::class.java,
        request.source.value,
      ),
    ).isZero()
  }

  private fun assertCompleted(request: TransferCommand) {
    assertThat(jdbc.booked(request.source)).isEqualTo(7_000)
    assertThat(jdbc.booked(request.destination)).isEqualTo(3_000)
    assertThat(jdbc.transferCount(request.reference)).isEqualTo(1)
    assertThat(jdbc.effects(request.reference)).containsExactly("DEBIT:3000", "CREDIT:3000")
  }

  private fun JdbcTemplate.booked(account: AccountId): Long? = query(
    """
    select b.booked_minor from finops.ledger_account_balance b
    join finops.ledger_account a on a.id = b.ledger_account_id where a.customer_account_id = ?
    """.trimIndent(),
    { rs, _ -> rs.getLong(1) },
    account.value,
  ).singleOrNull()

  private fun JdbcTemplate.transferCount(reference: UUID): Int? =
    queryForObject("select count(*) from finops.transfer where business_reference = ?", Int::class.java, reference)

  private fun JdbcTemplate.effects(reference: UUID): List<String> = queryForList(
    """
    select p.direction || ':' || p.amount_minor from finops.transfer t
    join finops.journal_entry j on j.id = t.journal_entry_id and j.sealed
    join finops.ledger_posting p on p.journal_entry_id = j.id
    where t.business_reference = ? order by p.line_number
    """.trimIndent(),
    String::class.java,
    reference,
  )

  private fun withCommitAbort(request: TransferCommand, state: String, count: Int, action: () -> Unit) {
    jdbc.execute("create sequence finops.test_retry_attempts")
    try {
      withDeferredTrigger(
        request,
        """
        if nextval('finops.test_retry_attempts') <= $count then
          raise exception 'Injected after seal' using errcode = '$state';
        end if;
        """.trimIndent(),
        action,
      )
    } finally {
      jdbc.execute("drop sequence finops.test_retry_attempts")
    }
  }

  private fun withDeferredTrigger(request: TransferCommand, body: String, action: () -> Unit) {
    jdbc.execute(
      """
      create function finops.test_retry_after_seal() returns trigger language plpgsql as $$
      begin
        if new.business_reference = '${request.reference}' and exists (
          select 1 from finops.journal_entry where id = new.journal_entry_id and sealed
        ) then
          $body
        end if;
        return null;
      end;
      $$;
      create constraint trigger test_retry_after_seal after insert on finops.transfer
        deferrable initially deferred for each row execute function finops.test_retry_after_seal();
      """.trimIndent(),
    )
    try {
      action()
    } finally {
      jdbc.execute(
        "drop trigger test_retry_after_seal on finops.transfer; drop function finops.test_retry_after_seal()",
      )
    }
  }
}
