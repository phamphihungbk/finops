package com.finops.ledger.internal

import com.finops.PostgresTestConfiguration
import com.finops.account.AccountEligibility
import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.account.internal.AccountAction
import com.finops.account.internal.AccountService
import com.finops.ledger.FundingResult
import com.finops.ledger.LedgerService
import com.finops.ledger.PostingDirection
import com.finops.shared.Currency
import com.finops.shared.Money
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class)
internal class LedgerFundingIntegrationTest @Autowired constructor(
  private val accounts: AccountService,
  private val eligibility: AccountEligibility,
  private val ledger: LedgerService,
  private val jdbc: JdbcTemplate,
  private val transactions: TransactionTemplate,
) {
  private val amount = Money.of("100.00", Currency.EUR)

  @Test
  fun `funding provisions a liability and records both legs and paginated history`() {
    val account = accounts.activeAccount()
    val reference = UUID.randomUUID()
    val first = ledger.fund(account, amount, reference) as FundingResult.Posted
    val entry = requireNotNull(ledger.findJournal(first.journalId))
    assertThat(entry.details.businessReference).isEqualTo(reference)
    assertThat(entry.details.currency).isEqualTo(Currency.EUR)
    assertThat(entry.postings.map { it.direction }).containsExactly(PostingDirection.DEBIT, PostingDirection.CREDIT)
    assertThat(entry.postings.map { it.amount }).containsExactly(amount, amount)
    val liability = entry.postings.last().ledgerAccountId
    assertThat(
      jdbc.queryForObject(
        "select customer_account_id from finops.ledger_account where id = ?",
        UUID::class.java,
        liability.value,
      ),
    ).isEqualTo(account.value)
    val second = ledger.fund(account, amount, UUID.randomUUID()) as FundingResult.Posted
    assertThat(ledger.history(liability, limit = 1).map { it.journalId }).containsExactly(second.journalId)
    assertThat(ledger.history(liability, limit = 1, offset = 1).map { it.journalId }).containsExactly(first.journalId)
  }

  @Test
  fun `funding rejects invalid amount missing inactive and mismatched accounts without creating a journal`() {
    val pending = accounts.open(CustomerId(UUID.randomUUID()), Currency.EUR).id
    val reference = UUID.randomUUID()
    assertThat(ledger.fund(pending, Money.zero(Currency.EUR), reference)).isEqualTo(FundingResult.InvalidAmount)
    assertThat(ledger.fund(AccountId(UUID.randomUUID()), amount, reference)).isEqualTo(FundingResult.AccountNotFound)
    assertThat(ledger.fund(pending, amount, reference)).isEqualTo(FundingResult.AccountIneligible)
    assertThatThrownBy { eligibility.lockEligibility(pending) }.hasMessageContaining("transaction")
    accounts.transition(pending, AccountAction.ACTIVATE)
    assertThat(ledger.fund(pending, Money.of("1", Currency.JPY), reference)).isEqualTo(FundingResult.CurrencyMismatch)
    assertThat(countReference(reference)).isZero()
    assertThat(countLiabilities(pending)).isZero()
  }

  @Test
  fun `a failed second posting rolls back the first posting header and provisioned account`() {
    val account = accounts.activeAccount()
    val reference = UUID.randomUUID()
    jdbc.execute(
      """
      CREATE FUNCTION finops.test_fail_second_posting() RETURNS trigger LANGUAGE plpgsql AS $$
      BEGIN
        IF NEW.line_number = 2 AND EXISTS (
          SELECT 1 FROM finops.journal_entry j JOIN finops.ledger_posting p ON p.journal_entry_id = j.id
          WHERE j.business_reference = '$reference' AND j.id = NEW.journal_entry_id AND p.line_number = 1
        ) THEN
          RAISE EXCEPTION 'Injected failure after first posting' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
      END;
      $$;
      CREATE TRIGGER test_fail_second_posting BEFORE INSERT ON finops.ledger_posting
        FOR EACH ROW EXECUTE FUNCTION finops.test_fail_second_posting();
      """.trimIndent(),
    )
    try {
      val countSql = "select count(*) from finops.ledger_posting"
      val before = jdbc.queryForObject(countSql, Long::class.javaObjectType)
      val balancesSql = "select * from finops.ledger_account_balance order by ledger_account_id"
      val balancesBefore = jdbc.queryForList(balancesSql)
      assertThatThrownBy { ledger.fund(account, amount, reference) }
        .hasStackTraceContaining("Injected failure after first posting")
      assertThat(countReference(reference)).isZero()
      assertThat(countLiabilities(account)).isZero()
      assertThat(jdbc.queryForObject(countSql, Long::class.javaObjectType)).isEqualTo(before)
      assertThat(jdbc.queryForList(balancesSql)).isEqualTo(balancesBefore)
      assertThat(ledger.fund(account, amount, UUID.randomUUID())).isInstanceOf(FundingResult.Posted::class.java)
    } finally {
      jdbc.execute("drop trigger test_fail_second_posting on finops.ledger_posting")
      jdbc.execute("drop function finops.test_fail_second_posting()")
    }
  }

  @Test
  fun `concurrent duplicate reference across different accounts commits one effect`() {
    val first = accounts.activeAccount()
    val second = accounts.activeAccount()
    val reference = UUID.randomUUID()
    val results = race({ ledger.fund(first, amount, reference) }, { ledger.fund(second, amount, reference) })
    val winner = results.filterIsInstance<FundingResult.Posted>().single()
    assertThat(results).containsExactlyInAnyOrder(winner, FundingResult.DuplicateReference)
    assertThat(countReference(reference)).isEqualTo(1)
    assertThat(countLiabilities(first) + countLiabilities(second)).isEqualTo(1)
    assertThat(ledger.findJournal(winner.journalId)?.postings).hasSize(2)
  }

  @Test
  fun `concurrent distinct funding operations reuse one customer ledger account`() {
    val account = accounts.activeAccount()
    val results = race(
      { ledger.fund(account, amount, UUID.randomUUID()) },
      { ledger.fund(account, amount, UUID.randomUUID()) },
    )
    val posted = results.filterIsInstance<FundingResult.Posted>()
    assertThat(posted).hasSize(2)
    assertThat(countLiabilities(account)).isEqualTo(1)
    val liabilities = posted.map { requireNotNull(ledger.findJournal(it.journalId)).postings.last().ledgerAccountId }
    assertThat(liabilities.distinct()).hasSize(1)
  }

  @Test
  fun `funding waits for account lifecycle lock and rechecks committed eligibility`() {
    val account = accounts.activeAccount()
    val reference = UUID.randomUUID()
    Executors.newSingleThreadExecutor().use { worker ->
      val result = transactions.execute {
        accounts.transition(account, AccountAction.BLOCK)
        val blocker = checkNotNull(jdbc.queryForObject("select pg_backend_pid()", Int::class.javaObjectType))
        worker.submit<FundingResult> { ledger.fund(account, amount, reference) }.also {
          awaitBlocked(blocker)
        }
      }
      assertThat(checkNotNull(result).get(10, TimeUnit.SECONDS)).isEqualTo(FundingResult.AccountIneligible)
    }
    assertThat(countReference(reference)).isZero()
    assertThat(countLiabilities(account)).isZero()
  }

  private fun countReference(reference: UUID): Int = checkNotNull(
    jdbc.queryForObject(
      "select count(*) from finops.journal_entry where business_reference = ?",
      Int::class.javaObjectType,
      reference,
    ),
  )

  private fun countLiabilities(account: AccountId): Int = checkNotNull(
    jdbc.queryForObject(
      "select count(*) from finops.ledger_account where customer_account_id = ?",
      Int::class.javaObjectType,
      account.value,
    ),
  )

  private fun awaitBlocked(blocker: Int) {
    val observer = TransactionTemplate(checkNotNull(transactions.transactionManager)).apply {
      propagationBehavior = TransactionTemplate.PROPAGATION_REQUIRES_NEW
    }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (System.nanoTime() < deadline) {
      val blocked = observer.execute {
        jdbc.queryForObject(
          "select exists (select 1 from pg_stat_activity where ? = any(pg_blocking_pids(pid)))",
          Boolean::class.javaObjectType,
          blocker,
        )
      }
      if (blocked == true) return
      Thread.sleep(25)
    }
    error("Funding did not wait for the account lock")
  }

  private fun race(first: () -> FundingResult, second: () -> FundingResult): List<FundingResult> =
    Executors.newFixedThreadPool(2).use { workers ->
      val barrier = CyclicBarrier(2)
      listOf(first, second).map { fund ->
        workers.submit<FundingResult> {
          barrier.await(5, TimeUnit.SECONDS)
          fund()
        }
      }.map { it.get(10, TimeUnit.SECONDS) }
    }
}

internal fun AccountService.activeAccount(): AccountId = open(CustomerId(UUID.randomUUID()), Currency.EUR).id.also {
  transition(it, AccountAction.ACTIVATE)
}
