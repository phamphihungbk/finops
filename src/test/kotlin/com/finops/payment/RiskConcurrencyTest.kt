package com.finops.payment

import com.finops.ledger.ReservationResult
import com.finops.shared.sqlState
import com.finops.transfer.TransferResult
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener

internal class RiskConcurrencyTest : RiskAssessmentFixture() {
  @Test
  fun `RA-12 RA-16 final shared lock waits across midnight after acquiring all reservation locks`() {
    val before = Instant.parse("2035-09-10T23:59:59Z")
    time(before)
    RiskSimulatorProcess(now = before.minusSeconds(1)).use { simulator ->
      RiskTestWiring.client = simulator.client(budget)
      awaitReservationAcrossMidnight(before, reserveIntent())
      assertThat(usage()).containsExactly(2_000L)
      assertThat(chargeDay()).isEqualTo(LocalDate.parse("2035-09-11"))
    }
  }

  @Test
  fun `RA-13 a commit after midnight retains the day sampled during admission`() {
    val before = Instant.parse("2035-09-10T23:59:59Z")
    time(before)
    RiskSimulatorProcess(now = before.minusSeconds(1)).use { simulator ->
      RiskTestWiring.client = simulator.client(budget)
      val payment = reserveIntent()
      val staged = CountDownLatch(1)
      val commit = CountDownLatch(1)
      val listener = object : TransactionExecutionListener {
        override fun beforeCommit(transaction: TransactionExecution) {
          if (transaction.transactionName != "payment-reservation") return
          staged.countDown()
          check(commit.await(8, SECONDS))
        }
      }
      listen(listener) {
        Executors.newSingleThreadExecutor().use { workers ->
          val pending = workers.submit<ReservationResult> { payments.reserve(actor, payment.id, payment.version) }
          try {
            check(staged.await(8, SECONDS))
            assertThat(charges()).isEmpty()
            time(before.plusSeconds(2))
          } finally {
            commit.countDown()
          }
          assertThat(pending.get(8, SECONDS)).isInstanceOf(ReservationResult.Reserved::class.java)
        }
      }
      assertThat(chargeDay()).isEqualTo(LocalDate.parse("2035-09-10"))
    }
  }

  @Test
  fun `RA-14 a transfer and reservation cannot both spend the shared final capacity`() = useSimulator {
    policy(3_000, 3_000)
    val command = transfer()
    val payment = reserveIntent()
    val candidates = runTogether(
      { transfers.execute(actor, command, UUID.randomUUID()) },
      { payments.reserve(actor, payment.id, payment.version) },
    )
    val results = listOf(candidates.first, candidates.second)
    assertThat(results.count { it is TransferResult.Completed || it is ReservationResult.Reserved }).isEqualTo(1)
    assertThat(
      results.count {
        it == TransferResult.Rejection.LIMIT_EXCEEDED || it == ReservationResult.Rejection.LIMIT_EXCEEDED
      },
    ).isEqualTo(1)
    assertThat(charges()).hasSize(1)
    assertThat(usage()).containsExactly(2_000L)
  }

  @Test
  fun `RA-15 concurrent first use and later charges reconcile with the durable counter`() = useSimulator {
    val first = transfer()
    val second = reserveIntent()
    val third = reserveIntent()
    verifySuccessfulPair(
      runTogether(
        { transfers.execute(actor, first, UUID.randomUUID()) },
        { payments.reserve(actor, second.id, second.version) },
      ),
    )
    val fourth = transfer()
    verifySuccessfulPair(
      runTogether(
        { transfers.execute(actor, fourth, UUID.randomUUID()) },
        { payments.reserve(actor, third.id, third.version) },
      ),
    )
    assertThat(charges()).hasSize(4)
    assertThat(usage()).containsExactly(charges().sumOf { it["amount_minor"] as Long })
  }

  private fun awaitReservationAcrossMidnight(before: Instant, payment: PaymentIntent) {
    independentConnection().use { blocker ->
      blocker.autoCommit = false
      val pid = holdBudget(blocker)
      Executors.newSingleThreadExecutor().use { workers ->
        val request = workers.submit<ReservationResult> { payments.reserve(actor, payment.id, payment.version) }
        try {
          awaitBlocked(pid)
          assertLocked("select id from finops.account where id = ? for update nowait", payment.sourceAccount.value)
          assertLocked(
            "select ledger_account_id from finops.ledger_account_balance " +
              "where ledger_account_id = ? for update nowait",
            liability(payment.sourceAccount),
          )
          assertLocked("select id from finops.payment where id = ? for update nowait", payment.id.value)
          time(before.plusSeconds(1))
        } finally {
          blocker.rollback()
        }
        assertThat(request.get(8, SECONDS)).isInstanceOf(ReservationResult.Reserved::class.java)
      }
    }
  }

  private fun chargeDay(): LocalDate = checkNotNull(
    observer.queryForObject(
      "select budget_day from finops_risk.charge",
      LocalDate::class.java,
    ),
  )

  private fun assertLocked(query: String, key: UUID) {
    assertThat(catchThrowable { observer.queryForList(query, key) }?.sqlState()).isEqualTo("55P03")
  }

  private fun holdBudget(connection: Connection): Int {
    connection.prepareStatement("select pg_advisory_xact_lock(hashtextextended(? || ':EUR', 6202))").use {
      it.setString(1, actor.value.toString())
      it.execute()
    }
    return connection.createStatement().use { stmt ->
      stmt.executeQuery("select pg_backend_pid()").use {
        check(it.next())
        it.getInt(1)
      }
    }
  }

  private fun verifySuccessfulPair(results: Pair<TransferResult, ReservationResult>) {
    assertThat(results.first).isInstanceOf(TransferResult.Completed::class.java)
    assertThat(results.second).isInstanceOf(ReservationResult.Reserved::class.java)
  }

  private fun <A, B> runTogether(a: () -> A, b: () -> B): Pair<A, B> {
    val barrier = CyclicBarrier(2)
    return Executors.newFixedThreadPool(2).use { pool ->
      val first = pool.submit<A> {
        barrier.await(8, SECONDS)
        a()
      }
      val second = pool.submit<B> {
        barrier.await(8, SECONDS)
        b()
      }
      first.get(10, SECONDS) to second.get(10, SECONDS)
    }
  }
}
