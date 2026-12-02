package com.finops.ledger.internal

import com.finops.PostgresTestConfiguration
import com.finops.account.AccountId
import com.finops.account.internal.AccountService
import com.finops.ledger.FundingResult
import com.finops.ledger.LedgerService
import com.finops.shared.Currency
import com.finops.shared.Money
import io.kotest.property.Arb
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class)
internal class BalanceProjectionIntegrationTest @Autowired constructor(
  private val accounts: AccountService,
  private val ledger: LedgerService,
  private val jdbc: JdbcTemplate,
  private val transactions: TransactionTemplate,
) {
  @Test
  fun `concurrent EUR 30 and EUR 50 credits bring a funded EUR 100 account to EUR 180`() {
    val account = accounts.activeAccount()
    assertThat(fund(account, 10_000)).isInstanceOf(FundingResult.Posted::class.java)
    assertThat(race({ fund(account, 3_000) }, { fund(account, 5_000) }))
      .allMatch { it is FundingResult.Posted }
    assertThat(booked(account)).isEqualTo(18_000L)
    assertThat(discrepancies()).isEmpty()
  }

  @Test
  fun `credits to different customers serialize on shared cash and preserve both deltas`() {
    val first = accounts.activeAccount()
    val second = accounts.activeAccount()
    val cashQuery = """
      select b.booked_minor from finops.ledger_account_balance b
      join finops.ledger_account a on a.id = b.ledger_account_id where a.code = 'SIM_CASH_EUR'
    """.trimIndent()
    val before = checkNotNull(jdbc.queryForObject(cashQuery, Long::class.javaObjectType))

    assertThat(race({ fund(first, 3_000) }, { fund(second, 5_000) })).allMatch { it is FundingResult.Posted }
    assertThat(booked(first)).isEqualTo(3_000L)
    assertThat(booked(second)).isEqualTo(5_000L)
    assertThat(jdbc.queryForObject(cashQuery, Long::class.javaObjectType)).isEqualTo(before + 8_000L)
    assertThat(discrepancies()).isEmpty()
  }

  @Test
  fun `duplicate concurrent references apply one financial effect`() {
    val account = accounts.activeAccount()
    val key = UUID.randomUUID()
    val results = race({ fund(account, 3_000, key) }, { fund(account, 3_000, key) })
    assertThat(results.filterIsInstance<FundingResult.Posted>()).hasSize(1)
    assertThat(results).contains(FundingResult.DuplicateReference)
    assertThat(booked(account)).isEqualTo(3_000L)
    assertThat(discrepancies()).isEmpty()
  }

  @Test
  fun `failure applying a projection rolls back both posting and projection changes`() {
    val account = accounts.activeAccount()
    val posted = fund(account, 500) as FundingResult.Posted
    val liability = requireNotNull(ledger.findJournal(posted.journalId)).postings.last().ledgerAccountId.value
    val reference = UUID.randomUUID()
    val projections = "select * from finops.ledger_account_balance order by ledger_account_id"
    val count = "select count(*) from finops.ledger_posting"
    val before = jdbc.queryForList(projections)
    val postingCount = jdbc.queryForObject(count, Long::class.javaObjectType)
    injectProjectionFailure(liability)
    try {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
      assertThatThrownBy { fund(account, 200, reference) }.hasStackTraceContaining("Injected projection failure")
      assertThat(
        jdbc.queryForObject(
          "select count(*) from finops.journal_entry where business_reference = ?",
          Long::class.javaObjectType,
          reference,
        ),
      ).isZero()
      assertThat(jdbc.queryForList(projections)).isEqualTo(before)
      assertThat(jdbc.queryForObject(count, Long::class.javaObjectType)).isEqualTo(postingCount)
    } finally {
      jdbc.execute("drop trigger test_fail_balance_update on finops.ledger_account_balance")
      jdbc.execute("drop function finops.test_fail_balance_update()")
    }
    assertThat(fund(account, 200, reference)).isInstanceOf(FundingResult.Posted::class.java)
    assertThat(booked(account)).isEqualTo(700L)
    assertThat(discrepancies()).isEmpty()
  }

  @Test
  fun `verification detects missing and changed rows and repair is idempotent`() {
    val accountsToCorrupt = List(2) { accounts.activeAccount() }
    val ids = accountsToCorrupt.map { id ->
      val posted = fund(id, 12_345) as FundingResult.Posted
      requireNotNull(ledger.findJournal(posted.journalId)).postings.last().ledgerAccountId.value
    }
    jdbc.update("update finops.ledger_account_balance set booked_minor = 1 where ledger_account_id = ?", ids.first())
    jdbc.update("delete from finops.ledger_account_balance where ledger_account_id = ?", ids.last())
    try {
      val drift = discrepancies()
      assertThat(drift.map { it["ledger_account_id"] }).containsExactlyInAnyOrderElementsOf(ids)
      assertThat(drift.single { it["ledger_account_id"] == ids.last() }["booked_minor"]).isNull()
      assertThat(discrepancies()).isEqualTo(drift)
    } finally {
      jdbc.execute(repairSql())
    }
    assertThat(discrepancies()).isEmpty()
    val query = "select * from finops.ledger_account_balance order by ledger_account_id"
    val repaired = jdbc.queryForList(query)
    jdbc.execute(repairSql())
    assertThat(jdbc.queryForList(query)).isEqualTo(repaired)
  }

  @Test
  fun `repair locks wait for a financial writer before deriving balances`() {
    val account = accounts.activeAccount()
    Executors.newSingleThreadExecutor().use { worker ->
      val result = transactions.execute {
        assertThat(fund(account, 331)).isInstanceOf(FundingResult.Posted::class.java)
        val blocker = checkNotNull(jdbc.queryForObject("select pg_backend_pid()", Int::class.javaObjectType))
        worker.submit { jdbc.execute(repairSql()) }.also {
          assertThat(awaitBlockedRepair(blocker)).isTrue()
        }
      }
      checkNotNull(result).get(10, TimeUnit.SECONDS)
    }
    assertThat(booked(account)).isEqualTo(331L)
    assertThat(discrepancies()).isEmpty()
  }

  @Test
  fun `generated funding sequences agree with independent history and duplicate counts`() {
    runBlocking {
      checkAll(12, Arb.list(Arb.long(1, 100_000), 2..6)) { amounts ->
        val account = accounts.activeAccount()
        for (amount in amounts) {
          val reference = UUID.randomUUID()
          assertThat(fund(account, amount, reference)).isInstanceOf(FundingResult.Posted::class.java)
          assertThat(fund(account, amount, reference)).isEqualTo(FundingResult.DuplicateReference)
        }
        assertThat(booked(account)).isEqualTo(amounts.sum())
        assertThat(discrepancies()).isEmpty()
      }
    }
  }

  private fun injectProjectionFailure(liability: UUID) {
    jdbc.execute(
      """
      CREATE FUNCTION finops.test_fail_balance_update() RETURNS trigger LANGUAGE plpgsql AS $$
      BEGIN
        RAISE EXCEPTION 'Injected projection failure' USING ERRCODE = '23514';
      END;
      $$;
      CREATE TRIGGER test_fail_balance_update BEFORE UPDATE ON finops.ledger_account_balance
        FOR EACH ROW WHEN (OLD.ledger_account_id = '$liability')
        EXECUTE FUNCTION finops.test_fail_balance_update();
      """.trimIndent(),
    )
  }

  private fun fund(account: AccountId, cents: Long, reference: UUID = UUID.randomUUID()) =
    ledger.fund(account, Money.ofMinorUnits(cents, Currency.EUR), reference)

  private fun booked(account: AccountId): Long? = jdbc.queryForObject(
    """
    select b.booked_minor from finops.ledger_account_balance b
    join finops.ledger_account a on a.id = b.ledger_account_id where a.customer_account_id = ?
    """.trimIndent(),
    Long::class.javaObjectType,
    account.value,
  )

  private fun discrepancies() = jdbc.queryForList(Files.readString(Path.of("scripts/verify-ledger-balances.sql")))

  private fun repairSql() = Files.readAllLines(Path.of("scripts/rebuild-ledger-balances.sql"))
    .filterNot { it.startsWith("\\") }
    .joinToString("\n")

  private fun awaitBlockedRepair(blocker: Int): Boolean {
    val observer = TransactionTemplate(checkNotNull(transactions.transactionManager)).apply {
      propagationBehavior = TransactionTemplate.PROPAGATION_REQUIRES_NEW
    }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
    while (System.nanoTime() < deadline) {
      val blocked = observer.execute {
        jdbc.queryForObject(
          "select exists (select 1 from pg_stat_activity where ? = any(pg_blocking_pids(pid)))",
          Boolean::class.javaObjectType,
          blocker,
        )
      }
      if (blocked == true) return true
      Thread.sleep(25)
    }
    return false
  }

  private fun race(first: () -> FundingResult, second: () -> FundingResult): List<FundingResult> =
    Executors.newFixedThreadPool(2).use { workers ->
      val barrier = CyclicBarrier(2)
      listOf(first, second).map { action ->
        workers.submit<FundingResult> {
          barrier.await(5, TimeUnit.SECONDS)
          action()
        }
      }.map { it.get(10, TimeUnit.SECONDS) }
    }
}
