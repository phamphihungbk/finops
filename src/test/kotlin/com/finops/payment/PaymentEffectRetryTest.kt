package com.finops.payment

import com.finops.ledger.PaymentEffect
import com.finops.shared.sqlState
import java.sql.Connection
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.TransactionSynchronizationManager

internal class PaymentEffectRetryTest : SettlementFixture() {
  @Autowired private lateinit var dataSource: DataSource

  @Test
  fun `PS-30 both apply operations start fresh only after independent rollback and JDBC cleanup`() {
    for (reverse in listOf(false, true)) {
      val payment = if (reverse) settled() else observed(ProviderOutcome.SUCCEEDED)
      val command = command(payment, reverse)
      val original = row(payment.id)
      injectSerialization(payment, 2) {
        observe({ xid ->
          assertThat(status(xid)).isEqualTo("aborted")
          assertThat(row(payment.id)).isEqualTo(original)
        }) { attempts ->
          assertThat(command()).isNotInstanceOf(PaymentEffect.Rejection::class.java)
          assertThat(attempts).doesNotHaveDuplicates()
          assertThat(attempts.map(::status)).containsExactly("aborted", "aborted", "committed")
        }
      }
    }
  }

  @Test
  fun `PS-30 a real PostgreSQL deadlock aborts the first attempt and retry applies once`() {
    val payment = observed(ProviderOutcome.REJECTED)
    val lock = payment.id.value.leastSignificantBits
    withTrigger(payment, "perform pg_advisory_xact_lock($lock);") {
      independentConnection().use { blocker ->
        blocker.autoCommit = false
        val pid = holdAdvisory(blocker, lock)
        Executors.newSingleThreadExecutor().use { worker ->
          val pending = worker.submit<PaymentEffect> { apply(payment) }
          try {
            awaitBlocked(pid)
            blocker.prepareStatement("select id from finops.account where id = ? for update").use { statement ->
              statement.setObject(1, payment.sourceAccount.value)
              statement.executeQuery().use { assertThat(it.next()).isTrue() }
            }
          } finally {
            blocker.rollback()
          }
          assertThat(pending.get(12, SECONDS)).isEqualTo(PaymentEffect.Released)
        }
      }
    }
    assertThat(reload(payment).version).isEqualTo(payment.version + 1)
  }

  @Test
  fun `PS-31 exhausted and excluded failures stop without another transaction`() {
    val payment = observed(ProviderOutcome.SUCCEEDED)
    val before = financial.capture()
    injectSerialization(payment, 3) {
      observe { attempts ->
        assertThat(catchThrowable { apply(payment) }?.sqlState()).isEqualTo("40001")
        assertThat(attempts.map(::status)).containsExactly("aborted", "aborted", "aborted")
      }
    }
    withPaymentWriteFailure(payment, "23514", "after") {
      observe { attempts ->
        assertThat(catchThrowable { apply(payment) }?.sqlState()).isEqualTo("23514")
        assertThat(attempts.map(::status)).containsExactly("aborted")
      }
    }
    assertThat(financial.capture()).isEqualTo(before)
  }

  @Test
  fun `PS-31 lost commit response is surfaced and exact replay discovers the committed result`() {
    for (reverse in listOf(false, true)) {
      val payment = if (reverse) settled() else observed(ProviderOutcome.SUCCEEDED)
      val command = command(payment, reverse)
      val listeners = manager.transactionExecutionListeners.toList()
      val failure = TransactionSystemException("Synthetic lost transaction response")
      manager.setTransactionExecutionListeners(
        listeners + object : TransactionExecutionListener {
          override fun afterCommit(transaction: TransactionExecution, failure: Throwable?) {
            if (isApply(transaction)) throw this@PaymentEffectRetryTest.lostResponse()
          }
        },
      )
      try {
        observe { attempts ->
          assertThat(catchThrowable { command() }).hasMessage(failure.message)
          assertThat(attempts.map(::status)).containsExactly("committed")
        }
      } finally {
        manager.setTransactionExecutionListeners(listeners)
      }
      val committed = row(payment.id)
      assertThat(command()).isNotInstanceOf(PaymentEffect.Rejection::class.java)
      assertThat(row(payment.id)).isEqualTo(committed)
    }
  }

  private fun command(payment: PaymentIntent, reverse: Boolean): () -> PaymentEffect {
    if (!reverse) return { apply(payment) }
    val verified = storedConfirmation(payment)
    return { settlement.reverse(payment.id, verified.reversalId, payment.version) }
  }

  private fun lostResponse() = TransactionSystemException("Synthetic lost transaction response")

  private fun status(xid: String) = observer.queryForObject("select pg_xact_status(?::xid8)", String::class.java, xid)

  private fun isApply(transaction: TransactionExecution) =
    transaction.transactionName in setOf("payment-outcome-apply", "payment-reversal-apply")

  private fun observe(beforeRetry: (String) -> Unit = {}, action: (List<String>) -> Unit) {
    val owner = Thread.currentThread()
    val attempts = mutableListOf<String>()
    val listeners = manager.transactionExecutionListeners.toList()
    val listener = object : TransactionExecutionListener {
      override fun beforeBegin(transaction: TransactionExecution) {
        if (Thread.currentThread() == owner && isApply(transaction) && attempts.isNotEmpty()) {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
          assertThat(TransactionSynchronizationManager.hasResource(dataSource)).isFalse()
          beforeRetry(attempts.last())
        }
      }

      override fun afterBegin(transaction: TransactionExecution, failure: Throwable?) {
        if (Thread.currentThread() == owner && isApply(transaction) && failure == null) {
          attempts += checkNotNull(jdbc.queryForObject("select pg_current_xact_id()::text", String::class.java))
        }
      }
    }
    manager.setTransactionExecutionListeners(listeners + listener)
    try {
      action(attempts)
    } finally {
      manager.setTransactionExecutionListeners(listeners)
    }
  }

  private fun holdAdvisory(connection: Connection, key: Long): Int = connection.createStatement().use { sql ->
    sql.execute("set local deadlock_timeout = '10s'")
    sql.execute("select pg_advisory_xact_lock($key)")
    sql.executeQuery("select pg_backend_pid()").use {
      check(it.next())
      it.getInt(1)
    }
  }

  private fun injectSerialization(payment: PaymentIntent, count: Int, action: () -> Unit) {
    jdbc.execute("create sequence finops.phase54_test_attempt")
    try {
      withTrigger(
        payment,
        """
        if nextval('finops.phase54_test_attempt') <= $count then
          raise exception 'phase54 retry test' using errcode = '40001';
        end if;
        """.trimIndent(),
        action,
      )
    } finally {
      jdbc.execute("drop sequence finops.phase54_test_attempt")
    }
  }

  private fun withTrigger(payment: PaymentIntent, body: String, action: () -> Unit) {
    jdbc.execute(
      """
      create function finops.phase54_retry_test() returns trigger language plpgsql as $$
      begin
        if new.id = '${payment.id.value}' then $body end if;
        return new;
      end;
      $$;
      create trigger phase54_retry_test after update on finops.payment
      for each row execute function finops.phase54_retry_test()
      """.trimIndent(),
    )
    try {
      action()
    } finally {
      jdbc.execute("drop trigger phase54_retry_test on finops.payment; drop function finops.phase54_retry_test()")
    }
  }
}
