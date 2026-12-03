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
import com.finops.transfer.internal.FINGERPRINT_VERSION
import com.finops.transfer.internal.fingerprint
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
    val transfer = (transfers.submit(actor, request) as TransferResult.Completed).transfer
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
      assertThat(transfers.submit(actor, request)).isEqualTo(rejection)
      assertThat(count(request.reference)).isZero()
    }
    assertThat(transfers.submit(CustomerId(UUID.randomUUID()), command(source, destination, 1)))
      .isEqualTo(Rejection.SOURCE_NOT_FOUND)
    assertThat(transfers.submit(actor, command(destination, source, 1))).isEqualTo(Rejection.INSUFFICIENT_FUNDS)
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
      assertThat(transfers.submit(actor, request)).isEqualTo(Rejection.BALANCE_LIMIT)
      assertThat(count(request.reference)).isZero()
      assertThat(booked(source)).isEqualTo(2)
      assertThat(booked(destination)).isEqualTo(Long.MAX_VALUE - 1)
      assertThat(transfers.submit(actor, command(source, destination, 1)))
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
      assertThatThrownBy { transfers.submit(actor, request) }.hasStackTraceContaining("Injected after transfer seal")
      assertThat(count(request.reference)).isZero()
      assertThat(booked(source)).isEqualTo(100)
      assertThat(booked(destination)).isNull()
      assertThat(internalJournals(source)).isZero()
    } finally {
      jdbc.execute("drop trigger test_transfer_commit on finops.transfer; drop function finops.test_transfer_commit()")
    }
    assertThat(transfers.submit(actor, request)).isInstanceOf(TransferResult.Completed::class.java)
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
    val transfer = (transfers.submit(actor, command(source, destination, 10)) as TransferResult.Completed).transfer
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
    val results = race({ transfers.submit(actor, first) }, { transfers.submit(actor, second) })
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
    val duplicates = race({ transfers.submit(actor, first) }, { transfers.submit(actor, first) })
    val completed = duplicates.filterIsInstance<TransferResult.Completed>()
    assertThat(completed.map { it.replayed }).containsExactlyInAnyOrder(false, true)
    assertThat(completed.map { it.transfer.id }.distinct()).hasSize(1)
    assertThat(booked(first.source)).isEqualTo(70)

    val one = command(account(opening = 100), account(), 30)
    val two = command(account(opening = 100), account(), 40).copy(reference = one.reference)
    val conflicts = race({ transfers.submit(actor, one) }, { transfers.submit(actor, two, UUID.randomUUID()) })
    val winner = conflicts.filterIsInstance<TransferResult.Completed>().single().transfer.command
    assertThat(conflicts).contains(Rejection.CONFLICTING_REFERENCE)
    assertThat(count(one.reference)).isEqualTo(1)
    assertThat(booked(one.source)!! + booked(two.source)!!).isEqualTo(200 - winner.amount.minorUnits)
  }

  @Test
  fun `same key arbitrates across disjoint account pairs and changed payloads`() {
    val first = command(account(opening = 100), account(), 30)
    val second = command(account(opening = 100), account(), 40)
    val key = UUID.randomUUID()
    val results = race({ transfers.submit(actor, first, key) }, { transfers.submit(actor, second, key) })
    val winner = results.filterIsInstance<TransferResult.Completed>().single()
    assertThat(results).contains(Rejection.IDEMPOTENCY_KEY_MISMATCH)
    assertThat(checkNotNull(count(first.reference)) + checkNotNull(count(second.reference))).isEqualTo(1)
    assertThat(
      checkNotNull(internalJournals(first.source)) + checkNotNull(internalJournals(second.source)),
    ).isEqualTo(1)
    for (id in listOf(first.source, second.source, winner.transfer.command.destination)) {
      assertThat(booked(id)).isEqualTo(reconstruct(id))
    }
  }

  @Test
  fun `different customers independently claim the same request key`() {
    val another = CustomerId(UUID.randomUUID())
    val first = command(account(opening = 100), account(), 30)
    val second = command(account(another, opening = 100), account(another), 30)
    val key = UUID.randomUUID()
    val results = race({ transfers.submit(actor, first, key) }, { transfers.submit(another, second, key) })
    assertThat(results.filterIsInstance<TransferResult.Completed>().map { it.replayed })
      .containsExactly(false, false)
    for (request in listOf(first, second)) {
      assertThat(booked(request.source)).isEqualTo(70).isEqualTo(reconstruct(request.source))
      assertThat(booked(request.destination)).isEqualTo(30).isEqualTo(reconstruct(request.destination))
      assertThat(internalJournals(request.source)).isEqualTo(1)
    }
  }

  @Test
  fun `legacy rows reject a fresh key without adding a binding or another posting`() {
    val first = command(account(opening = 100), account(), 20)
    val posted = (transfers.submit(actor, first) as TransferResult.Completed).transfer
    val legacy = first.copy(reference = UUID.randomUUID())
    val legacyId = UUID.randomUUID()
    val journalId = UUID.randomUUID()
    transactions.executeWithoutResult {
      insertTransfer(legacy, legacyId, journalId)
      stageJournal(posted.journalId.value, legacyId, journalId)
    }
    assertThat(transfers.submit(actor, legacy, UUID.randomUUID())).isEqualTo(Rejection.CONFLICTING_REFERENCE)
    assertThat(
      jdbc.queryForObject("select idempotency_key from finops.transfer where id = ?", UUID::class.java, legacyId),
    )
      .isNull()
    assertThat(internalJournals(legacy.source)).isEqualTo(2)
    assertThat(booked(legacy.source)).isEqualTo(60).isEqualTo(reconstruct(legacy.source))
  }

  @Test
  fun `key lookup rechecks the original source before revealing a mismatch`() {
    val original = command(account(opening = 100), account(), 30)
    val changed = original.copy(source = account(opening = 100))
    val key = UUID.randomUUID()
    assertThat(transfers.submit(actor, original, key)).isInstanceOf(TransferResult.Completed::class.java)
    // Only the test's migration-owner connection can inject this loss of access.
    val changeOwner = "update finops.account set customer_id = ? where id = ?"
    jdbc.update(changeOwner, UUID.randomUUID(), original.source.value)
    try {
      assertThat(transfers.submit(actor, original, key)).isEqualTo(Rejection.SOURCE_NOT_FOUND)
      assertThat(transfers.submit(actor, changed, key)).isEqualTo(Rejection.SOURCE_NOT_FOUND)
      assertThat(booked(changed.source)).isEqualTo(100)
      assertThat(booked(original.source)).isEqualTo(70)
      assertThat(count(original.reference)).isEqualTo(1)
    } finally {
      jdbc.update(changeOwner, actor.value, original.source.value)
    }
  }

  @Test
  fun `a historical successful key still replays without a new ledger effect`() {
    val first = command(account(opening = 100), account(), 20)
    val posted = (transfers.submit(actor, first) as TransferResult.Completed).transfer
    val historical = first.copy(reference = UUID.randomUUID())
    val id = UUID.randomUUID()
    val key = UUID.randomUUID()
    val journalId = UUID.randomUUID()
    transactions.executeWithoutResult {
      insertHistorical(historical, id, journalId, key, posted.id.value)
      insertCompletionEvent(id)
      stageJournal(posted.journalId.value, id, journalId)
    }
    val replay = transfers.submit(actor, historical, key) as TransferResult.Completed
    assertThat(replay.replayed).isTrue()
    assertThat(replay.transfer.id.value).isEqualTo(id)
    assertThat(replay.transfer.createdAt.toString()).isEqualTo("2000-01-01T00:00:00Z")
    assertThat(replay.response.body).contains("2000-01-01T00:00:00Z")
    assertThat(internalJournals(historical.source)).isEqualTo(2)
    assertThat(booked(historical.source)).isEqualTo(60).isEqualTo(reconstruct(historical.source))
  }

  private fun insertHistorical(command: TransferCommand, id: UUID, journal: UUID, key: UUID, template: UUID) {
    jdbc.update(
      """
      with fixture(id, journal, request_key, reference, fingerprint) as (
        values (?::uuid, ?::uuid, ?::uuid, ?::uuid, ?::text)
      )
      insert into finops.transfer
        (id, source_account_id, destination_account_id, amount_minor, currency, initiated_by,
         business_reference, status, created_at, completed_at, journal_entry_id, idempotency_key,
         fingerprint_version, request_fingerprint, replay_http_status, replay_location, replay_body, expected_event_id)
      select f.id, t.source_account_id, t.destination_account_id, t.amount_minor, t.currency, t.initiated_by,
        f.reference, t.status, '2000-01-01T00:00:00Z'::timestamptz, '2000-01-01T00:00:00Z'::timestamptz,
        f.journal, f.request_key, t.fingerprint_version, f.fingerprint, t.replay_http_status,
        '/api/v1/transfers/' || f.id, t.replay_body || jsonb_build_object(
          'id', f.id, 'reference', f.reference, 'createdAt', '2000-01-01T00:00:00Z', 'completedAt', '2000-01-01T00:00:00Z'), gen_random_uuid()
      from finops.transfer t cross join fixture f where t.id = ?
      """.trimIndent(),
      id,
      journal,
      key,
      command.reference,
      command.fingerprint(FINGERPRINT_VERSION),
      template,
    )
  }

  @Test
  fun `opposite directions share a deterministic lock order`() {
    val source = account(opening = 100)
    val destination = account(opening = 100)
    val forward = command(source, destination, 80)
    val backward = command(destination, source, 50)
    val results = race({ transfers.submit(actor, forward) }, { transfers.submit(actor, backward) })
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
          worker.submit<TransferResult> { transfers.submit(actor, request) }.also { awaitBlocked(blocker) }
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
          worker.submit<TransferResult> { transfers.submit(actor, request) }.also { awaitBlocked(blocker) }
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
          val result = transfers.submit(actor, request)
          if (amount <= available) {
            val transfer = (result as TransferResult.Completed).transfer
            val postings = checkNotNull(ledger.findJournal(transfer.journalId)).postings
            assertThat(postings.map { it.amount }).containsExactly(request.amount, request.amount)
            assertThat((transfers.submit(actor, request) as TransferResult.Completed).replayed).isTrue()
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

  private fun insertTransfer(command: TransferCommand, id: UUID, journal: UUID) {
    jdbc.update(
      """
    insert into finops.transfer
      (id, source_account_id, destination_account_id, amount_minor, currency, initiated_by,
       business_reference, status, created_at, completed_at, journal_entry_id, expected_event_id)
    values (?, ?, ?, ?, 'EUR', ?, ?, 'COMPLETED', now(), now(), ?, gen_random_uuid())
      """.trimIndent(),
      id,
      command.source.value,
      command.destination.value,
      command.amount.minorUnits,
      actor.value,
      command.reference,
      journal,
    )
    insertCompletionEvent(id)
  }

  private fun insertCompletionEvent(transferId: UUID) {
    jdbc.update(
      """
      insert into finops.outbox_event (event_id, event_type, schema_version, transfer_id, occurred_at)
      select expected_event_id, 'TransferCompleted', 1, id, completed_at from finops.transfer where id = ?
      """.trimIndent(),
      transferId,
    )
  }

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

internal fun TransferService.submit(actor: CustomerId, command: TransferCommand, key: UUID = command.reference) =
  execute(actor, command, key)
