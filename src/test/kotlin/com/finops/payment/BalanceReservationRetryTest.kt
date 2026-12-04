package com.finops.payment

import com.finops.account.internal.AccountAction
import com.finops.ledger.ReservationResult
import com.finops.shared.RetryingTransaction
import com.finops.shared.sqlState
import java.sql.SQLException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

internal class BalanceReservationRetryTest : BalanceReservationFixture() {
  @Autowired private lateinit var dataSource: DataSource

  @Test
  fun `BR-26 reserve and cancel retry serialization aborts after independent rollback and JDBC cleanup`() {
    for (cancel in listOf(false, true)) {
      val payment = created(funded(1000))
      if (cancel) payments.reserve(actor, payment.id, 0)
      val before = row(payment.id)
      val beforeHold = hold(payment.id)
      injectSerializationFailures(payment, 2) {
        observeAttempts(beforeRetry = { prior ->
          assertThat(status(prior)).isEqualTo("aborted")
          assertThat(row(payment.id)).isEqualTo(before)
          assertThat(hold(payment.id)).isEqualTo(beforeHold)
        }) { attempts ->
          val outcome = if (cancel) payments.cancel(actor, payment.id, 1) else payments.reserve(actor, payment.id, 0)
          assertThat(outcome).isInstanceOf(
            if (cancel) ReservationResult.Cancelled::class.java else ReservationResult.Reserved::class.java,
          )
          assertThat(attempts).hasSize(3).doesNotHaveDuplicates()
          assertThat(attempts.map(::status)).containsExactly("aborted", "aborted", "committed")
        }
      }
    }
  }

  @Test
  fun `BR-26 retry rechecks eligibility after the earlier transaction rolls back`() {
    val source = funded(1000)
    val payment = created(source)
    injectSerializationFailures(payment, 1) {
      observeAttempts(beforeRetry = {
        assertThat(status(it)).isEqualTo("aborted")
        accounts.transition(source, AccountAction.BLOCK)
      }) { attempts ->
        assertThat(payments.reserve(actor, payment.id, 0)).isEqualTo(ReservationResult.Rejection.SOURCE_INELIGIBLE)
        assertThat(attempts.map(::status)).containsExactly("aborted", "committed")
      }
    }
    assertThat(repository.find(payment.id)).isEqualTo(payment)
    assertThat(hold(payment.id)).isNull()
  }

  @Test
  fun `BR-26 a real PostgreSQL deadlock aborts the first attempt and the second commits`() {
    val source = funded(1000)
    val payment = created(source)
    val advisory = payment.id.value.leastSignificantBits
    withTrigger(payment, "perform pg_advisory_xact_lock($advisory);") {
      independentConnection().use { blocker ->
        blocker.autoCommit = false
        val pid = lockAdvisory(blocker, advisory)
        Executors.newSingleThreadExecutor().use { worker ->
          val pending = worker.submit<ReservationResult> {
            var result: ReservationResult? = null
            observeAttempts(beforeRetry = { assertThat(status(it)).isEqualTo("aborted") }) { attempts ->
              result = payments.reserve(actor, payment.id, 0)
              assertThat(attempts.map(::status)).containsExactly("aborted", "committed")
            }
            checkNotNull(result)
          }
          try {
            awaitBlocked(pid)
            blocker.prepareStatement("select id from finops.account where id = ? for update").use { statement ->
              statement.setObject(1, source.value)
              statement.executeQuery().use { assertThat(it.next()).isTrue() }
            }
          } finally {
            blocker.rollback()
          }
          assertThat(pending.get(12, SECONDS)).isInstanceOf(ReservationResult.Reserved::class.java)
        }
      }
    }
    assertThat(row(payment.id)).containsEntry("version", 1L)
    assertFunds(source, 1000, 575)
  }

  @Test
  fun `BR-27 exhausted and non-retryable failures surface without an extra reservation attempt`() {
    val payment = created(funded(1000))
    injectSerializationFailures(payment, 3) {
      observeAttempts { attempts ->
        assertThat(catchThrowable { payments.reserve(actor, payment.id, 0) }?.sqlState()).isEqualTo("40001")
        assertThat(attempts.map(::status)).containsExactly("aborted", "aborted", "aborted")
      }
    }
    assertThat(repository.find(payment.id)).isEqualTo(payment)
    payments.reserve(actor, payment.id, 0)
    val before = row(payment.id)
    withPaymentWriteFailure(payment, "55P03", "after") {
      observeAttempts { attempts ->
        assertThat(catchThrowable { payments.cancel(actor, payment.id, 1) }?.sqlState()).isEqualTo("55P03")
        assertThat(attempts.map(::status)).containsExactly("aborted")
      }
    }
    assertThat(row(payment.id)).isEqualTo(before)
    assertFunds(payment.sourceAccount, 1000, 575)
  }

  @Test
  fun `BR-27 unknown commit outcome is surfaced and manual retry discovers the committed hold`() {
    val payment = created(funded(1000))
    val lost = DataAccessResourceFailureException("test lost commit response", SQLException("connection lost", "08006"))
    observeAttempts(afterBegin = {
      TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
        override fun afterCommit(): Unit = throw lost
      })
    }) { attempts ->
      assertThat(catchThrowable { payments.reserve(actor, payment.id, 0) }).isSameAs(lost)
      assertThat(attempts.map(::status)).containsExactly("committed")
    }
    val before = row(payment.id)
    assertThat(payments.reserve(actor, payment.id, 0)).isInstanceOf(ReservationResult.Reserved::class.java)
    assertThat(row(payment.id)).isEqualTo(before)
  }

  @Test
  fun `BR-27 reporting an unconfirmed rollback prevents retry even with a retryable SQL state`() {
    val failure =
      TransactionSystemException("test rollback response lost", SQLException("rollback result unknown", "40001"))
    val failingManager = object : DataSourceTransactionManager(dataSource) {
      override fun doRollback(status: DefaultTransactionStatus) {
        super.doRollback(status)
        throw failure
      }
    }
    val transaction = RetryingTransaction(failingManager) { error("Unconfirmed rollback must not retry") }
    val actual = catchThrowable {
      transaction.execute {
        jdbc.execute("do $$ begin raise exception 'test aborted statement' using errcode = '40001'; end; $$")
      }
    }
    assertThat(actual).isSameAs(failure)
  }

  private fun lockAdvisory(connection: java.sql.Connection, advisory: Long): Int =
    connection.createStatement().use { statement ->
      statement.execute("set local deadlock_timeout = '10s'")
      statement.execute("select pg_advisory_xact_lock($advisory)")
      statement.executeQuery("select pg_backend_pid()").use { rows ->
        check(rows.next())
        rows.getInt(1)
      }
    }

  private fun status(xid: String) = observer.queryForObject("select pg_xact_status(?::xid8)", String::class.java, xid)

  private fun observeAttempts(
    beforeRetry: (String) -> Unit = {},
    afterBegin: () -> Unit = {},
    action: (List<String>) -> Unit,
  ) {
    val owner = Thread.currentThread()
    val attempts = mutableListOf<String>()
    val previous = manager.transactionExecutionListeners.toList()
    val listener = object : TransactionExecutionListener {
      private fun observes(tx: TransactionExecution) =
        Thread.currentThread() == owner && tx.transactionName == "payment-reservation"

      override fun beforeBegin(transaction: TransactionExecution) {
        if (observes(transaction) && attempts.isNotEmpty()) {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
          assertThat(TransactionSynchronizationManager.hasResource(dataSource)).isFalse()
          beforeRetry(attempts.last())
        }
      }

      override fun afterBegin(transaction: TransactionExecution, failure: Throwable?) {
        if (observes(transaction) && failure == null) {
          attempts += checkNotNull(jdbc.queryForObject("select pg_current_xact_id()::text", String::class.java))
          afterBegin()
        }
      }
    }
    manager.setTransactionExecutionListeners(previous + listener)
    try {
      action(attempts)
    } finally {
      manager.setTransactionExecutionListeners(previous)
    }
  }

  private fun injectSerializationFailures(payment: PaymentIntent, count: Int, action: () -> Unit) {
    jdbc.execute("create sequence finops.reservation_test_attempt")
    try {
      withTrigger(
        payment,
        """
        if nextval('finops.reservation_test_attempt') <= $count then
          raise exception 'test serialization abort' using errcode = '40001';
        end if;
        """.trimIndent(),
        action,
      )
    } finally {
      jdbc.execute("drop sequence finops.reservation_test_attempt")
    }
  }

  private fun withTrigger(payment: PaymentIntent, body: String, action: () -> Unit) {
    jdbc.execute(
      """
      create function finops.reservation_retry_test() returns trigger language plpgsql as $$
      begin
        if new.id = '${payment.id.value}' then $body end if;
        return new;
      end;
      $$;
      create trigger reservation_retry_test after update on finops.payment
      for each row execute function finops.reservation_retry_test()
      """.trimIndent(),
    )
    try {
      action()
    } finally {
      jdbc.execute(
        "drop trigger reservation_retry_test on finops.payment; drop function finops.reservation_retry_test()",
      )
    }
  }
}
