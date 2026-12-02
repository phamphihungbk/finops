package com.finops.transfer

import com.finops.PostgresTestConfiguration
import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.account.internal.AccountAction
import com.finops.account.internal.AccountService
import com.finops.ledger.JournalEntryId
import com.finops.ledger.LedgerService
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.internal.ReversalAdmin
import com.finops.transfer.internal.ReversalResult
import com.finops.transfer.internal.ReversalResult.Rejected
import com.finops.transfer.internal.TransferReversalService
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class, TransferReversalIntegrationTest.ClockConfiguration::class)
internal class TransferReversalIntegrationTest @Autowired constructor(
  private val accounts: AccountService,
  private val ledger: LedgerService,
  private val transfers: TransferService,
  private val reversals: TransferReversalService,
  private val jdbc: JdbcTemplate,
  private val transactions: TransactionTemplate,
) {
  @Autowired
  private lateinit var clock: ControlledReversalClock

  private val admin = ReversalAdmin("urn:finops:local", "operator")
  private val owner = CustomerId(UUID.randomUUID())
  private val recipient = CustomerId(UUID.randomUUID())

  @AfterEach
  fun resetClock() {
    clock.override.set(null)
    clock.onSample.set(null)
  }

  @Test
  fun `full inverse preserves history and matches independent projections`() {
    val original = transfer()
    val journal = checkNotNull(ledger.findJournal(original.journalId))
    val result = reverse(original) as ReversalResult.Completed
    val inverseId = jdbc.queryForObject(
      "select journal_entry_id from finops.transfer_reversal where id = ?",
      UUID::class.java,
      result.response.id,
    )
    val inverse = checkNotNull(ledger.findJournal(JournalEntryId(checkNotNull(inverseId))))
    assertThat(inverse.postings.map { it.ledgerAccountId to it.amount })
      .containsExactlyElementsOf(journal.postings.map { it.ledgerAccountId to it.amount })
    assertThat(
      inverse.postings.map {
        it.direction
      },
    ).containsExactlyElementsOf(journal.postings.map { it.direction }.reversed())
    assertThat(ledger.findJournal(original.journalId)?.postings).isEqualTo(journal.postings)
    assertBalances(original, 100, 0)
    assertThat(count(original)).isEqualTo(1)
  }

  @Test
  fun `unknown blocked expired and exact deadline requests post nothing`() {
    val original = transfer()
    val cutoff = original.completedAt.plus(Duration.ofDays(7))
    assertThat(reversals.execute(admin, TransferId(UUID.randomUUID()), UUID.randomUUID(), "Correction"))
      .isEqualTo(Rejected.TRANSFER_NOT_FOUND)
    listOf(original.command.source, original.command.destination).forEach {
      accounts.transition(it, AccountAction.BLOCK)
      assertThat(reverse(original)).isEqualTo(Rejected.ACCOUNT_INELIGIBLE)
      accounts.transition(it, AccountAction.UNBLOCK)
    }
    clock.override.set(cutoff)
    assertThat(reverse(original)).isEqualTo(Rejected.REVERSAL_EXPIRED)
    clock.override.set(cutoff.plusNanos(1_000))
    assertThat(reverse(original)).isEqualTo(Rejected.REVERSAL_EXPIRED)
    assertBalances(original, 70, 30)
    clock.override.set(cutoff.minusNanos(1_000))
    assertThat(reverse(original)).isInstanceOf(ReversalResult.Completed::class.java)
  }

  @Test
  fun `clock and lifecycle state are checked after account lock waits`() {
    val original = transfer()
    val cutoff = original.completedAt.plus(Duration.ofDays(7))
    clock.override.set(cutoff.minusSeconds(1))
    val expired = afterAccountWait(original.command.source, { reverse(original) }) { clock.override.set(cutoff) }
    assertThat(expired).isEqualTo(Rejected.REVERSAL_EXPIRED)
    clock.override.set(cutoff.minusSeconds(1))
    val blocked = afterAccountWait(original.command.source, { reverse(original) }) {
      accounts.transition(original.command.source, AccountAction.BLOCK)
    }
    assertThat(blocked).isEqualTo(Rejected.ACCOUNT_INELIGIBLE)
    assertBalances(original, 70, 30)
  }

  @Test
  fun `two operators contending for one transfer yield one effect`() {
    val original = transfer()
    val key = UUID.randomUUID()
    val results = race({ reverse(original, key) }, { reverse(original, key, admin.copy(subject = "other")) })
    assertThat(results.filterIsInstance<ReversalResult.Completed>()).hasSize(1)
    assertThat(results).contains(Rejected.ALREADY_REVERSED)
    assertThat(count(original)).isEqualTo(1)
    assertBalances(original, 100, 0)
  }

  @Test
  fun `concurrent matching calls replay and late collisions keep their scope`() {
    val original = transfer()
    val other = transfer()
    val key = UUID.randomUUID()
    val results = race({ reverse(original, key) }, { reverse(original, key) }).map { it as ReversalResult.Completed }
    assertThat(results.map { it.replayed }).containsExactlyInAnyOrder(false, true)
    assertThat(results[0].response).isEqualTo(results[1].response)
    clock.override.set(original.completedAt.plus(Duration.ofDays(8)))
    accounts.transition(original.command.source, AccountAction.BLOCK)
    assertThat(reverse(original, key)).isEqualTo(ReversalResult.Completed(results[0].response, replayed = true))
    assertThat(reverse(original, key, reason = "Different")).isEqualTo(Rejected.IDEMPOTENCY_KEY_MISMATCH)
    assertThat(reverse(other, key)).isEqualTo(Rejected.IDEMPOTENCY_KEY_MISMATCH)
    assertThat(reverse(original, key, admin.copy(subject = "other"))).isEqualTo(Rejected.ALREADY_REVERSED)
    assertThat(reverse(original)).isEqualTo(Rejected.ALREADY_REVERSED)
    assertThat(count(original)).isEqualTo(1)
    assertThat(count(other)).isZero()
  }

  @Test
  fun `competing debit wins before reversal and same key can retry after funding`() {
    val original = transfer()
    val debit = debitFromRecipient(original)
    val key = UUID.randomUUID()
    Executors.newFixedThreadPool(2).use { pool ->
      val (spend, reversal) = checkNotNull(
        transactions.execute {
          lockAccount(original.command.destination)
          val spend = pool.submit<TransferResult> { transfers.execute(recipient, debit, UUID.randomUUID()) }
          awaitAccountWait()
          val reversal = pool.submit<ReversalResult> { reverse(original, key) }
          awaitAccountWait(expected = 2)
          spend to reversal
        },
      )
      assertThat(spend.get(10, TimeUnit.SECONDS)).isInstanceOf(TransferResult.Completed::class.java)
      assertThat(reversal.get(10, TimeUnit.SECONDS)).isEqualTo(Rejected.INSUFFICIENT_FUNDS)
    }
    assertThat(count(original)).isZero()
    assertBalances(original, 70, 0)
    ledger.fund(original.command.destination, money(30), UUID.randomUUID())
    clock.override.set(original.completedAt.plus(Duration.ofDays(7)))
    assertThat(reverse(original, key)).isEqualTo(Rejected.REVERSAL_EXPIRED)
    clock.override.set(original.completedAt.plus(Duration.ofDays(7)).minusNanos(1_000))
    assertThat(reverse(original, key)).isInstanceOf(ReversalResult.Completed::class.java)
    assertBalances(original, 100, 0)
  }

  @Test
  fun `reversal winning the account locks makes competing debit fail`() {
    val original = transfer()
    val debit = debitFromRecipient(original)
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    Executors.newFixedThreadPool(2).use { pool ->
      clock.onSample.set {
        started.countDown()
        check(release.await(10, TimeUnit.SECONDS))
      }
      val winner = pool.submit<ReversalResult> { reverse(original) }
      try {
        check(started.await(10, TimeUnit.SECONDS))
        val loser = pool.submit<TransferResult> { transfers.execute(recipient, debit, UUID.randomUUID()) }
        awaitAccountWait()
        release.countDown()
        assertThat(winner.get(10, TimeUnit.SECONDS)).isInstanceOf(ReversalResult.Completed::class.java)
        assertThat(loser.get(10, TimeUnit.SECONDS)).isEqualTo(TransferResult.Rejection.INSUFFICIENT_FUNDS)
      } finally {
        release.countDown()
      }
    }
    assertBalances(original, 100, 0)
  }

  @Test
  fun `an overflowing reversal credit posts nothing`() {
    val original = transfer()
    val source = original.command.source
    setBooked(source, Long.MAX_VALUE)
    try {
      assertThat(reverse(original)).isEqualTo(Rejected.BALANCE_LIMIT)
      assertThat(count(original)).isZero()
    } finally {
      setBooked(source, 70)
    }
    assertBalances(original, 70, 30)
  }

  @Test
  fun `a post seal failure rolls back the inverse postings and releases the key`() {
    val original = transfer()
    val key = UUID.randomUUID()
    val before = postingCount()
    withCommitFailure(original, "23514", 1) {
      assertThatThrownBy { reverse(original, key) }.hasStackTraceContaining("Injected reversal failure")
      assertThat(failedAttempts()).isEqualTo(1)
      assertThat(count(original)).isZero()
      assertThat(postingCount()).isEqualTo(before)
      assertBalances(original, 70, 30)
      assertThat(reverse(original, key)).isInstanceOf(ReversalResult.Completed::class.java)
    }
    assertThat(postingCount()).isEqualTo(before + 2)
    assertBalances(original, 100, 0)
  }

  @Test
  fun `a confirmed abort retries on current eligibility and can commit one effect`() {
    val successful = transfer()
    withCommitFailure(successful, "40001", 1) {
      assertThat(reverse(successful)).isInstanceOf(ReversalResult.Completed::class.java)
      assertThat(failedAttempts()).isEqualTo(2)
    }
    assertBalances(successful, 100, 0)
    assertThat(count(successful)).isEqualTo(1)
    val expired = transfer()
    val samples = AtomicInteger()
    clock.onSample.set {
      if (samples.incrementAndGet() == 2) clock.override.set(expired.completedAt.plus(Duration.ofDays(7)))
    }
    withCommitFailure(expired, "40P01", 1) {
      assertThat(reverse(expired)).isEqualTo(Rejected.REVERSAL_EXPIRED)
      assertThat(failedAttempts()).isEqualTo(1)
      assertThat(samples.get()).isEqualTo(2)
    }
    assertThat(count(expired)).isZero()
    assertBalances(expired, 70, 30)
  }

  @Test
  fun `retry budget is bounded and connection failures and lock timeouts do not retry`() {
    val original = transfer()
    listOf("40001" to 3, "08006" to 1, "55P03" to 1).forEach { (state, attempts) ->
      withCommitFailure(original, state, 10) {
        val message = if (state == "08006") "JDBC rollback failed" else "Injected reversal failure"
        assertThatThrownBy { reverse(original) }.hasStackTraceContaining(message)
        assertThat(failedAttempts()).isEqualTo(attempts.toLong())
      }
      assertThat(count(original)).isZero()
      assertBalances(original, 70, 30)
    }
  }

  private fun reverse(
    transfer: Transfer,
    key: UUID = UUID.randomUUID(),
    actor: ReversalAdmin = admin,
    reason: String = "Correction",
  ): ReversalResult = reversals.execute(actor, transfer.id, key, reason)

  private fun transfer(): Transfer {
    val source = account(owner)
    val destination = account(recipient)
    ledger.fund(source, money(100), UUID.randomUUID())
    val command = TransferCommand(source, destination, money(30), UUID.randomUUID())
    return (transfers.execute(owner, command, UUID.randomUUID()) as TransferResult.Completed).transfer
  }

  private fun account(customer: CustomerId): AccountId = accounts.open(customer, Currency.EUR).id.also {
    accounts.transition(it, AccountAction.ACTIVATE)
  }

  private fun debitFromRecipient(transfer: Transfer): TransferCommand =
    TransferCommand(transfer.command.destination, account(owner), money(30), UUID.randomUUID())

  private fun money(amount: Long): Money = Money.ofMinorUnits(amount, Currency.EUR)

  private fun count(transfer: Transfer): Int? = jdbc.queryForObject(
    "select count(*) from finops.transfer_reversal where original_transfer_id = ?",
    Int::class.java,
    transfer.id.value,
  )

  private fun postingCount(): Int =
    checkNotNull(jdbc.queryForObject("select count(*) from finops.ledger_posting", Int::class.java))

  private fun failedAttempts(): Long? =
    jdbc.queryForObject("select last_value from finops.test_reversal_attempts", Long::class.java)

  private fun withCommitFailure(original: Transfer, state: String, failures: Int, action: () -> Unit) {
    jdbc.execute("create sequence finops.test_reversal_attempts")
    jdbc.execute(
      """
      create function finops.test_abort_reversal() returns trigger language plpgsql as '
      begin
        if new.original_transfer_id = ''${original.id.value}''::uuid
           and nextval(''finops.test_reversal_attempts'') <= $failures then
          raise exception ''Injected reversal failure'' using errcode = ''$state'';
        end if;
        return null;
      end'
      """.trimIndent(),
    )
    jdbc.execute(
      """
      create constraint trigger test_abort_reversal after insert on finops.transfer_reversal
      deferrable initially deferred for each row execute function finops.test_abort_reversal()
      """.trimIndent(),
    )
    try {
      action()
    } finally {
      jdbc.execute("drop trigger test_abort_reversal on finops.transfer_reversal")
      jdbc.execute("drop function finops.test_abort_reversal()")
      jdbc.execute("drop sequence finops.test_reversal_attempts")
    }
  }

  private fun assertBalances(original: Transfer, source: Long, destination: Long) {
    mapOf(
      original.command.source to source,
      original.command.destination to destination,
    ).forEach { (account, expected) ->
      val values = jdbc.queryForMap(
        """
        select b.booked_minor, coalesce(sum(case p.direction when 'CREDIT' then p.amount_minor else -p.amount_minor end),0)
          as independent
        from finops.ledger_account a join finops.ledger_account_balance b on b.ledger_account_id = a.id
        left join finops.ledger_posting p on p.ledger_account_id = a.id
        where a.customer_account_id = ? group by b.booked_minor
        """.trimIndent(),
        account.value,
      )
      assertThat(values["booked_minor"]).isEqualTo(expected)
      assertThat(values["independent"].toString()).isEqualTo(expected.toString())
    }
  }

  private fun setBooked(account: AccountId, amount: Long) {
    jdbc.update(
      """
      update finops.ledger_account_balance b set booked_minor = ?
      from finops.ledger_account a where a.id = b.ledger_account_id and a.customer_account_id = ?
      """.trimIndent(),
      amount,
      account.value,
    )
  }

  private fun race(first: () -> ReversalResult, second: () -> ReversalResult): List<ReversalResult> =
    Executors.newFixedThreadPool(2).use { pool ->
      val barrier = CyclicBarrier(2)
      listOf(first, second).map { action ->
        pool.submit<ReversalResult> {
          barrier.await(10, TimeUnit.SECONDS)
          action()
        }
      }.map { it.get(10, TimeUnit.SECONDS) }
    }

  private fun afterAccountWait(
    account: AccountId,
    action: () -> ReversalResult,
    beforeRelease: () -> Unit,
  ): ReversalResult = Executors.newSingleThreadExecutor().use { pool ->
    val waiter = checkNotNull(
      transactions.execute {
        lockAccount(account)
        val waiter = pool.submit<ReversalResult> { action() }
        awaitAccountWait()
        beforeRelease()
        waiter
      },
    )
    waiter.get(10, TimeUnit.SECONDS)
  }

  private fun lockAccount(account: AccountId) {
    jdbc.queryForObject("select id from finops.account where id = ? for update", UUID::class.java, account.value)
  }

  private fun awaitAccountWait(expected: Int = 1) {
    val cutoff = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
    while (System.nanoTime() < cutoff) {
      val waiting = jdbc.queryForObject(
        """
        select count(*) from pg_stat_activity
        where query like '%finops%account%' and cardinality(pg_blocking_pids(pid)) > 0
        """.trimIndent(),
        Int::class.java,
      )
      if (waiting == expected) return
      Thread.sleep(10)
      jdbc.execute("select pg_stat_clear_snapshot()")
    }
    error("Expected $expected account lock waiters")
  }

  @TestConfiguration(proxyBeanMethods = false)
  class ClockConfiguration {
    @Bean
    @Primary
    fun controlledReversalClock() = ControlledReversalClock()
  }

  class ControlledReversalClock : Clock() {
    val override = AtomicReference<Instant?>(null)
    val onSample = AtomicReference<(() -> Unit)?>(null)
    override fun instant(): Instant {
      onSample.get()?.invoke()
      return override.get() ?: Instant.now()
    }
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = fixed(instant(), zone)
  }
}
