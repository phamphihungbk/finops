package com.finops.payment

import com.finops.account.AccountId
import com.finops.account.internal.AccountAction
import com.finops.ledger.internal.LedgerBalanceQuery
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.TransferCommand
import com.finops.transfer.TransferService
import com.finops.transfer.internal.ReversalAdmin
import com.finops.transfer.internal.TransferReversalService
import com.finops.transfer.invariants.SnapshotReader
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener
import org.springframework.transaction.support.AbstractPlatformTransactionManager

internal abstract class BalanceReservationFixture : PaymentFixture() {
  @Autowired protected lateinit var balances: LedgerBalanceQuery

  @Autowired protected lateinit var transfers: TransferService

  @Autowired protected lateinit var reversals: TransferReversalService

  @Autowired protected lateinit var manager: AbstractPlatformTransactionManager

  protected val financial by lazy { SnapshotReader(observerSource) }

  protected fun money(minor: Long) = Money.ofMinorUnits(minor, Currency.EUR)

  protected fun active() = source().also { accounts.transition(it, AccountAction.ACTIVATE) }

  protected fun send(source: AccountId, destination: AccountId, minor: Long) =
    transfers.execute(actor, TransferCommand(source, destination, money(minor), UUID.randomUUID()), UUID.randomUUID())

  protected fun reverse(id: com.finops.transfer.TransferId) =
    reversals.execute(ReversalAdmin("urn:finops:test", "operator"), id, UUID.randomUUID(), "Synthetic correction")

  protected fun hold(id: PaymentId) =
    observer.queryForList("select * from finops.ledger_hold where payment_id = ?", id.value).singleOrNull()

  protected fun liability(source: AccountId) = checkNotNull(
    jdbc.queryForObject(
      "select id from finops.ledger_account where customer_account_id = ?",
      UUID::class.java,
      source.value,
    ),
  )

  protected fun assertFunds(source: AccountId, booked: Long, available: Long) {
    val result = checkNotNull(balances.findOwned(source, actor))
    val raw = financial.capture()
    raw.verifyRawPostings()
    val ledgerId = raw.ledgerAccount(source.value)
    val rawBooked = if (ledgerId == null) 0L else raw.projection(ledgerId).longValueExact()
    val rawHeld = observer.queryForList("select ledger_account_id, status, amount_minor from finops.ledger_hold")
      .filter { it["ledger_account_id"] == ledgerId && it["status"] == "ACTIVE" }
      .sumOf { it["amount_minor"] as Long }
    assertThat(result.booked.minorUnits).isEqualTo(rawBooked).isEqualTo(booked)
    assertThat(result.available.minorUnits).isEqualTo(rawBooked - rawHeld).isEqualTo(available)
  }

  protected fun awaitBlocked(blocker: Int) {
    val deadline = System.nanoTime() + SECONDS.toNanos(8)
    while (System.nanoTime() < deadline) {
      if (observer.queryForObject(
          "select exists (select 1 from pg_stat_activity where ? = any(pg_blocking_pids(pid)))",
          Boolean::class.java,
          blocker,
        ) == true
      ) {
        return
      }
      Thread.sleep(10)
    }
    error("PostgreSQL never observed the competing writer waiting on backend $blocker")
  }

  protected fun <A, B> inCommitOrder(first: () -> A, second: () -> B): Pair<A, B> {
    val firstStaged = CountDownLatch(1)
    val allowCommit = CountDownLatch(1)
    val isFirst = ThreadLocal<Boolean>()
    var firstPid = 0
    val previous = manager.transactionExecutionListeners.toList()
    val listener = object : TransactionExecutionListener {
      override fun beforeCommit(transaction: TransactionExecution) {
        if (isFirst.get() != true) return
        firstPid = checkNotNull(jdbc.queryForObject("select pg_backend_pid()", Int::class.java))
        firstStaged.countDown()
        check(allowCommit.await(10, SECONDS)) { "Test never allowed the first transaction to commit" }
      }
    }
    manager.setTransactionExecutionListeners(previous + listener)
    try {
      Executors.newFixedThreadPool(2).use { workers ->
        val a = workers.submit<A> {
          isFirst.set(true)
          try {
            first()
          } finally {
            isFirst.remove()
          }
        }
        try {
          check(firstStaged.await(10, SECONDS)) { "First writer did not reach its commit gate" }
          val b = workers.submit<B> { second() }
          awaitBlocked(firstPid)
          assertThat(b.isDone).isFalse()
          allowCommit.countDown()
          return a.get(10, SECONDS) to b.get(10, SECONDS)
        } finally {
          allowCommit.countDown()
        }
      }
    } finally {
      manager.setTransactionExecutionListeners(previous)
    }
  }

  protected fun <T> withPaymentWriteFailure(
    payment: PaymentIntent,
    state: String,
    timing: String,
    action: () -> T,
  ): T {
    jdbc.execute(
      """
      create function finops.fail_reservation_test() returns trigger language plpgsql as $$
      begin
        if new.id = '${payment.id.value}' then
          raise exception 'test reservation failure' using errcode = '$state';
        end if;
        return new;
      end;
      $$;
      create trigger fail_reservation_test $timing update on finops.payment
      for each row execute function finops.fail_reservation_test()
      """.trimIndent(),
    )
    try {
      return action()
    } finally {
      jdbc.execute("drop trigger fail_reservation_test on finops.payment; drop function finops.fail_reservation_test()")
    }
  }
}
