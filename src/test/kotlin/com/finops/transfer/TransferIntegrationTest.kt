package com.finops.transfer

import com.finops.PostgresTestConfiguration
import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.account.internal.AccountAction
import com.finops.account.internal.AccountService
import com.finops.ledger.FundingResult
import com.finops.ledger.JournalSource
import com.finops.ledger.LedgerService
import com.finops.ledger.PostingDirection
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.TransferResult.Rejection
import io.kotest.property.Arb
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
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
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class)
internal class TransferIntegrationTest @Autowired constructor(
  private val accounts: AccountService,
  private val ledger: LedgerService,
  private val transfers: TransferService,
  private val jdbc: JdbcTemplate,
  private val transactions: TransactionTemplate,
) {
  private val actor = CustomerId(UUID.randomUUID())

  @Test
  fun `completed transfer links both liabilities to one sealed journal`() {
    val source = account(opening = 10_000)
    val destination = account(CustomerId(UUID.randomUUID()), opening = 5_000)
    val request = command(source, destination, 3_000)
    val transfer = (transfers.execute(actor, request) as TransferResult.Completed).transfer
    val journal = checkNotNull(ledger.findJournal(transfer.journalId))
    assertThat(transfer.command).isEqualTo(request)
    assertThat(journal.details.source).isEqualTo(JournalSource.INTERNAL_TRANSFER)
    assertThat(journal.details.businessReference).isEqualTo(transfer.id.value)
    assertThat(journal.postings.map { it.direction }).containsExactly(PostingDirection.DEBIT, PostingDirection.CREDIT)
    assertThat(journal.postings.map { it.amount }).containsExactly(request.amount, request.amount)
    assertThat(booked(source)).isEqualTo(7_000)
    assertThat(booked(destination)).isEqualTo(8_000)
    assertThat(count(request.reference)).isEqualTo(1)
    assertThatThrownBy { jdbc.update("delete from finops.transfer where id = ?", transfer.id.value) }
      .hasStackTraceContaining("append-only")
  }

  @Test
  fun `invalid or ineligible commands leave no transfers or recipient liability`() {
    val source = account(opening = 10_000)
    val destination = account()
    val missing = AccountId(UUID.randomUUID())
    val pending = accounts.open(actor, Currency.EUR).id
    val cases = listOf(
      command(source, destination, 0) to Rejection.INVALID_AMOUNT,
      command(source, destination, -1) to Rejection.INVALID_AMOUNT,
      command(source, source, 1) to Rejection.SAME_ACCOUNT,
      command(missing, source, 1) to Rejection.SOURCE_NOT_FOUND,
      command(pending, source, 1) to Rejection.SOURCE_INELIGIBLE,
      command(source, pending, 1) to Rejection.DESTINATION_UNAVAILABLE,
      command(source, missing, 1) to Rejection.DESTINATION_UNAVAILABLE,
      command(source, destination, 1).copy(amount = Money.of("1", Currency.JPY)) to Rejection.CURRENCY_MISMATCH,
      command(source, destination, 15_000) to Rejection.INSUFFICIENT_FUNDS,
    )
    cases.forEach { (request, rejection) ->
      assertThat(transfers.execute(actor, request)).isEqualTo(rejection)
      assertThat(count(request.reference)).isZero()
    }
    assertThat(transfers.execute(CustomerId(UUID.randomUUID()), command(source, destination, 1)))
      .isEqualTo(Rejection.SOURCE_NOT_FOUND)
    assertThat(transfers.execute(actor, command(destination, source, 1))).isEqualTo(Rejection.INSUFFICIENT_FUNDS)
    assertThat(booked(source)).isEqualTo(10_000)
    assertThat(booked(destination)).isNull()
  }

  @Test
  fun `recipient overflow rolls back and the exact boundary is allowed`() {
    val source = account(opening = 2)
    val destination = account(opening = 1)
    val request = command(source, destination, 2)
    // An injected extreme projection exercises a defensive branch beyond the single EUR cash account's total.
    val changeProjection = """
      update finops.ledger_account_balance b set booked_minor = ?
      from finops.ledger_account a where a.id = b.ledger_account_id and a.customer_account_id = ?
    """.trimIndent()
    jdbc.update(changeProjection, Long.MAX_VALUE - 1, destination.value)
    try {
      assertThat(transfers.execute(actor, request)).isEqualTo(Rejection.BALANCE_LIMIT)
      assertThat(count(request.reference)).isZero()
      assertThat(booked(source)).isEqualTo(2)
      assertThat(booked(destination)).isEqualTo(Long.MAX_VALUE - 1)
      assertThat(transfers.execute(actor, command(source, destination, 1)))
        .isInstanceOf(TransferResult.Completed::class.java)
      assertThat(booked(destination)).isEqualTo(Long.MAX_VALUE)
    } finally {
      jdbc.update(changeProjection, reconstruct(destination), destination.value)
    }
  }

  @Test
  fun `deferred failure after sealing rolls back all financial state and releases reference`() {
    val source = account(opening = 100)
    val destination = account()
    val request = command(source, destination, 30)
    injectCommitFailure(request.reference)
    try {
      assertThatThrownBy { transfers.execute(actor, request) }.hasStackTraceContaining("Injected after transfer seal")
      assertThat(count(request.reference)).isZero()
      assertThat(booked(source)).isEqualTo(100)
      assertThat(booked(destination)).isNull()
      assertThat(internalJournals(source)).isZero()
    } finally {
      jdbc.execute("drop trigger test_transfer_commit on finops.transfer; drop function finops.test_transfer_commit()")
    }
    assertThat(transfers.execute(actor, request)).isInstanceOf(TransferResult.Completed::class.java)
  }

  @Test
  fun `database rejects an orphan transfer at commit`() {
    val source = account()
    val destination = account()
    val reference = UUID.randomUUID()
    assertThatThrownBy {
      transactions.executeWithoutResult {
        insertTransfer(
          command(source, destination, 1).copy(reference = reference),
          UUID.randomUUID(),
          UUID.randomUUID(),
        )
      }
    }.hasStackTraceContaining("transfer_journal_entry_id_currency_fkey")
    assertThat(count(reference)).isZero()
  }

  @Test
  fun `database rejects a sealed journal with missing or mismatched transfer linkage`() {
    val source = account(opening = 100)
    val destination = account(opening = 10)
    val transfer = (transfers.execute(actor, command(source, destination, 10)) as TransferResult.Completed).transfer
    for (includeTransfer in listOf(false, true)) {
      val journalId = UUID.randomUUID()
      val transferId = UUID.randomUUID()
      val mismatched = command(source, destination, 11)
      assertThatThrownBy {
        transactions.executeWithoutResult {
          if (includeTransfer) insertTransfer(mismatched, transferId, journalId)
          stageJournal(transfer.journalId.value, transferId, journalId)
        }
      }.hasStackTraceContaining("Transfer must match its sealed journal")
      assertThat(count(mismatched.reference)).isZero()
      assertThat(internalJournals(source)).isEqualTo(1)
      assertThat(booked(source)).isEqualTo(90)
      assertThat(booked(destination)).isEqualTo(20)
    }
  }

  @Test
  fun `two concurrent debits cannot overspend one source`() {
    val source = account(opening = 100)
    val first = command(source, account(), 80)
    val second = command(source, account(), 80)
    val results = race({ transfers.execute(actor, first) }, { transfers.execute(actor, second) })
    val winner = results.filterIsInstance<TransferResult.Completed>().single()
    assertThat(results).containsExactlyInAnyOrder(winner, Rejection.INSUFFICIENT_FUNDS)
    assertThat(booked(source)).isEqualTo(20)
    val losing = if (winner.transfer.command == first) second else first
    assertThat(booked(winner.transfer.command.destination)).isEqualTo(80)
    assertThat(booked(losing.destination)).isNull()
    assertThat(internalJournals(source)).isEqualTo(1)
  }

  @Test
  fun `racing equivalent and conflicting references each allow a single financial effect`() {
    val first = command(account(opening = 100), account(), 30)
    val duplicates = race({ transfers.execute(actor, first) }, { transfers.execute(actor, first) })
    assertThat(duplicates).contains(Rejection.DUPLICATE_REFERENCE)
    assertThat(duplicates.filterIsInstance<TransferResult.Completed>()).hasSize(1)
    assertThat(booked(first.source)).isEqualTo(70)

    val one = command(account(opening = 100), account(), 30)
    val two = command(account(opening = 100), account(), 40).copy(reference = one.reference)
    val conflicts = race({ transfers.execute(actor, one) }, { transfers.execute(actor, two) })
    val winner = conflicts.filterIsInstance<TransferResult.Completed>().single().transfer.command
    assertThat(conflicts).contains(Rejection.CONFLICTING_REFERENCE)
    assertThat(count(one.reference)).isEqualTo(1)
    assertThat(booked(one.source)!! + booked(two.source)!!).isEqualTo(200 - winner.amount.minorUnits)
  }

  @Test
  fun `opposite directions share a deterministic lock order`() {
    val source = account(opening = 100)
    val destination = account(opening = 100)
    val forward = command(source, destination, 80)
    val backward = command(destination, source, 50)
    val results = race({ transfers.execute(actor, forward) }, { transfers.execute(actor, backward) })
    assertThat(results.filterIsInstance<TransferResult.Completed>()).hasSize(2)
    assertThat(booked(source)).isEqualTo(70)
    assertThat(booked(destination)).isEqualTo(130)
  }

  @Test
  fun `transfer waits for a destination lifecycle change and observes the committed block`() {
    val source = account(opening = 100)
    val destination = account()
    val request = command(source, destination, 80)
    Executors.newSingleThreadExecutor().use { worker ->
      val result = checkNotNull(
        transactions.execute {
          accounts.transition(destination, AccountAction.BLOCK)
          val blocker = checkNotNull(jdbc.queryForObject("select pg_backend_pid()", Int::class.javaObjectType))
          worker.submit<TransferResult> { transfers.execute(actor, request) }.also { awaitBlocked(blocker) }
        },
      )
      assertThat(result.get(10, TimeUnit.SECONDS)).isEqualTo(Rejection.DESTINATION_UNAVAILABLE)
    }
    assertThat(count(request.reference)).isZero()
    assertThat(booked(source)).isEqualTo(100)
  }

  @Test
  fun `transfer waits for funding and sees the newly committed funds`() {
    val source = account(opening = 20)
    val destination = account()
    val request = command(source, destination, 80)
    Executors.newSingleThreadExecutor().use { worker ->
      val result = checkNotNull(
        transactions.execute {
          val funding = ledger.fund(source, Money.ofMinorUnits(100, Currency.EUR), UUID.randomUUID())
          assertThat(funding).isInstanceOf(FundingResult.Posted::class.java)
          val blocker = checkNotNull(jdbc.queryForObject("select pg_backend_pid()", Int::class.javaObjectType))
          worker.submit<TransferResult> { transfers.execute(actor, request) }.also { awaitBlocked(blocker) }
        },
      )
      assertThat(result.get(10, TimeUnit.SECONDS)).isInstanceOf(TransferResult.Completed::class.java)
    }
    assertThat(count(request.reference)).isEqualTo(1)
    assertThat(booked(source)).isEqualTo(40).isEqualTo(reconstruct(source))
    assertThat(booked(destination)).isEqualTo(80).isEqualTo(reconstruct(destination))
  }

  @Test
  fun `generated transfer sequences conserve value and projections match journal reconstruction`() {
    runBlocking {
      val amounts = Arb.long(1, 200)
      checkAll(10, amounts, amounts, Arb.list(Arb.long(-200, 200), 3..6)) { left, right, steps ->
        val first = account(opening = left)
        val second = account(opening = right)
        val expected = mutableMapOf(first to left, second to right)
        for (step in steps.filter { it != 0L }) {
          val (source, destination) = if (step > 0) first to second else second to first
          val amount = kotlin.math.abs(step)
          val request = command(source, destination, amount)
          val available = expected.getValue(source)
          val result = transfers.execute(actor, request)
          if (amount <= available) {
            val transfer = (result as TransferResult.Completed).transfer
            val postings = checkNotNull(ledger.findJournal(transfer.journalId)).postings
            assertThat(postings.map { it.amount }).containsExactly(request.amount, request.amount)
            assertThat(transfers.execute(actor, request)).isEqualTo(Rejection.DUPLICATE_REFERENCE)
            expected[source] = available - amount
            expected[destination] = expected.getValue(destination) + amount
          } else {
            assertThat(result).isEqualTo(Rejection.INSUFFICIENT_FUNDS)
            assertThat(count(request.reference)).isZero()
          }
          assertThat(expected.values.sum()).isEqualTo(left + right)
          assertThat(expected.values).allMatch { it >= 0 }
          expected.forEach { (id, balance) ->
            assertThat(booked(id)).isEqualTo(balance)
            assertThat(reconstruct(id)).isEqualTo(balance)
          }
        }
      }
    }
  }

  private fun insertTransfer(command: TransferCommand, id: UUID, journal: UUID) = jdbc.update(
    """
    insert into finops.transfer
      (id, source_account_id, destination_account_id, amount_minor, currency, initiated_by,
       business_reference, status, created_at, completed_at, journal_entry_id)
    values (?, ?, ?, ?, 'EUR', ?, ?, 'COMPLETED', now(), now(), ?)
    """.trimIndent(),
    id,
    command.source.value,
    command.destination.value,
    command.amount.minorUnits,
    actor.value,
    command.reference,
    journal,
  )

  private fun stageJournal(original: UUID, reference: UUID, id: UUID) {
    jdbc.update(
      """
      insert into finops.journal_entry (id, source_type, business_reference, currency, recorded_at, effective_at)
      values (?, 'INTERNAL_TRANSFER', ?, 'EUR', now(), now())
      """.trimIndent(),
      id,
      reference,
    )
    jdbc.update(
      """
      insert into finops.ledger_posting (journal_entry_id, line_number, ledger_account_id, currency, direction, amount_minor)
      select ?, line_number, ledger_account_id, currency, direction, amount_minor
      from finops.ledger_posting where journal_entry_id = ?
      """.trimIndent(),
      id,
      original,
    )
    jdbc.update("update finops.journal_entry set sealed = true where id = ?", id)
  }

  private fun account(owner: CustomerId = actor, opening: Long = 0): AccountId =
    accounts.open(owner, Currency.EUR).id.also {
      accounts.transition(it, AccountAction.ACTIVATE)
      if (opening > 0) {
        assertThat(ledger.fund(it, Money.ofMinorUnits(opening, Currency.EUR), UUID.randomUUID()))
          .isInstanceOf(FundingResult.Posted::class.java)
      }
    }

  private fun command(source: AccountId, destination: AccountId, amount: Long) =
    TransferCommand(source, destination, Money.ofMinorUnits(amount, Currency.EUR), UUID.randomUUID())

  private fun count(reference: UUID): Int? =
    jdbc.queryForObject("select count(*) from finops.transfer where business_reference = ?", Int::class.java, reference)

  private fun booked(id: AccountId): Long? = jdbc.query(
    """
    select b.booked_minor from finops.ledger_account_balance b
    join finops.ledger_account a on a.id = b.ledger_account_id where a.customer_account_id = ?
    """.trimIndent(),
    { rs, _ -> rs.getLong(1) },
    id.value,
  ).singleOrNull()

  private fun reconstruct(id: AccountId): Long? = jdbc.queryForObject(
    """
    select coalesce(sum(case p.direction when 'CREDIT' then p.amount_minor else -p.amount_minor end), 0)
    from finops.ledger_posting p join finops.ledger_account a on a.id = p.ledger_account_id
    join finops.journal_entry j on j.id = p.journal_entry_id and j.sealed where a.customer_account_id = ?
    """.trimIndent(),
    Long::class.java,
    id.value,
  )

  private fun internalJournals(id: AccountId): Int? = jdbc.queryForObject(
    """
    select count(*) from finops.journal_entry j join finops.ledger_posting p on p.journal_entry_id = j.id
    join finops.ledger_account a on a.id = p.ledger_account_id
    where j.source_type = 'INTERNAL_TRANSFER' and a.customer_account_id = ?
    """.trimIndent(),
    Int::class.java,
    id.value,
  )

  private fun injectCommitFailure(reference: UUID) = jdbc.execute(
    """
    create function finops.test_transfer_commit() returns trigger language plpgsql as $$
    begin
      if new.business_reference = '$reference' and exists (
        select 1 from finops.journal_entry where id = new.journal_entry_id and sealed
      ) then
        raise exception 'Injected after transfer seal' using errcode = '23514';
      end if;
      return null;
    end;
    $$;
    create constraint trigger test_transfer_commit after insert on finops.transfer
      deferrable initially deferred for each row execute function finops.test_transfer_commit();
    """.trimIndent(),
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
          Boolean::class.java,
          blocker,
        )
      }
      if (blocked == true) return
      Thread.sleep(25)
    }
    error("Transfer did not wait for the account lock")
  }

  private fun race(first: () -> TransferResult, second: () -> TransferResult): List<TransferResult> =
    Executors.newFixedThreadPool(2).use { workers ->
      val start = CyclicBarrier(2)
      listOf(first, second).map { execute ->
        workers.submit<TransferResult> {
          start.await(5, TimeUnit.SECONDS)
          execute()
        }
      }.map { it.get(10, TimeUnit.SECONDS) }
    }
}
