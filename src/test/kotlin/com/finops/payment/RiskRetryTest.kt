package com.finops.payment

import com.finops.ledger.ReservationResult
import com.finops.risk.internal.RiskDecisionClient
import com.finops.transfer.TransferCommand
import com.finops.transfer.TransferResult
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.TransactionSynchronizationManager

internal class RiskRetryTest : RiskAssessmentFixture() {
  @Test
  fun `RA-32 real database serialization abort rolls back and resamples next day with the same approval`() {
    val before = Instant.parse("2035-09-10T23:59:59Z")
    time(before)
    val source = funded(20_000)
    val command = transfer(source)
    val key = UUID.randomUUID()
    val attempts = AtomicInteger()
    val listener = object : TransactionExecutionListener {
      override fun beforeBegin(transaction: TransactionExecution) {
        if (transaction.transactionName != "internal-transfer" || attempts.incrementAndGet() != 2) return
        assertClean()
        assertThat(charges()).isEmpty()
        assertThat(usage()).isEmpty()
        time(before.plusSeconds(2))
      }
    }
    RiskSimulatorProcess(now = before.minusSeconds(1)).use { simulator ->
      RiskTestWiring.client = simulator.client(budget)
      stageSerializationFailure(command.reference) {
        assertThat(listen(listener) { transfers.execute(actor, command, key) })
          .isInstanceOf(TransferResult.Completed::class.java)
      }
    }
    assertThat(attempts.get()).isEqualTo(2)
    assertThat(RiskTestWiring.calls.get()).isEqualTo(1)
    assertThat(observer.queryForObject("select budget_day from finops_risk.charge", LocalDate::class.java))
      .isEqualTo(LocalDate.parse("2035-09-11"))
    assertThat(usage()).containsExactly(2_000L)
  }

  @Test
  fun `RA-32 PostgreSQL detects a real deadlock after a charge and retries with the same approval`() = useSimulator {
    val command = transfer()
    val key = UUID.randomUUID()
    val lock = UUID.randomUUID().leastSignificantBits
    val xids = mutableListOf<String>()
    val listener = object : TransactionExecutionListener {
      override fun afterBegin(transaction: TransactionExecution, beginFailure: Throwable?) {
        if (transaction.transactionName != "internal-transfer" || beginFailure != null) return
        jdbc.execute("set local deadlock_timeout = '1s'")
        xids += checkNotNull(jdbc.queryForObject("select pg_current_xact_id()::text", String::class.java))
      }
    }
    deadlockTrigger(command, lock) {
      listen(listener) {
        assertThat(raceDeadlock(command, key, lock)).isInstanceOf(TransferResult.Completed::class.java)
      }
    }
    assertThat(
      xids.map {
        observer.queryForObject("select pg_xact_status(?::xid8)", String::class.java, it)
      },
    ).containsExactly("aborted", "committed")
    assertThat(RiskTestWiring.calls.get()).isEqualTo(1)
    assertThat(usage()).containsExactly(2_000L)
    assertThat(charges()).hasSize(1)
  }

  @Test
  fun `RA-33 approval expires waiting for the last lock and refresh sees cleanup before HTTP`() = useSimulator(
    "NEAR_EXPIRY",
  ) { simulator ->
    val payment = reserveIntent()
    RiskTestWiring.client = RiskDecisionClient { request ->
      assertClean()
      if (RiskTestWiring.calls.get() == 2) {
        assertThat(hold(payment.id)).isNull()
        assertThat(charges()).isEmpty()
        observer.queryForList("select id from finops.payment where id = ? for update nowait", payment.id.value)
      }
      simulator.client(budget).decide(request)
    }
    independentConnection().use { blocker ->
      blocker.autoCommit = false
      val pid = blocker.createStatement().use { sql ->
        sql.execute("select pg_advisory_xact_lock(hashtextextended('${actor.value}:EUR', 6202))")
        sql.executeQuery("select pg_backend_pid()").use {
          check(it.next())
          it.getInt(1)
        }
      }
      Executors.newSingleThreadExecutor().use { workers ->
        val pending = workers.submit<ReservationResult> { payments.reserve(actor, payment.id, payment.version) }
        try {
          awaitBlocked(pid)
          time(RISK_TEST_TIME.plusSeconds(1))
        } finally {
          blocker.rollback()
        }
        assertThat(pending.get(8, SECONDS)).isInstanceOf(ReservationResult.Reserved::class.java)
      }
    }
    assertThat(RiskTestWiring.calls.get()).isEqualTo(2)
    assertThat(usage()).containsExactly(2_000L)
  }

  @Test
  fun `RA-34 persistent expiry consumes three attempts with no fourth risk call`() = useSimulator("EXPIRED") {
    val payment = reserveIntent()
    val attempts = AtomicInteger()
    val listener = object : TransactionExecutionListener {
      override fun beforeBegin(transaction: TransactionExecution) {
        if (transaction.transactionName == "payment-reservation") attempts.incrementAndGet()
      }
    }
    assertThat(listen(listener) { payments.reserve(actor, payment.id, payment.version) })
      .isEqualTo(ReservationResult.Rejection.RISK_UNAVAILABLE)
    assertThat(attempts.get()).isEqualTo(3)
    assertThat(RiskTestWiring.calls.get()).isEqualTo(3)
    assertThat(hold(payment.id)).isNull()
    assertThat(charges()).isEmpty()
  }

  @Test
  fun `RA-35 unusable refreshed approval ends without financial effects`() = useSimulator("EXPIRED_THEN_BAD") {
    val payment = reserveIntent()
    assertThat(
      payments.reserve(actor, payment.id, payment.version),
    ).isEqualTo(ReservationResult.Rejection.RISK_UNAVAILABLE)
    assertThat(RiskTestWiring.calls.get()).isEqualTo(2)
    assertThat(hold(payment.id)).isNull()
    assertThat(usage()).isEmpty()
  }

  @Test
  fun `RA-35 authenticated refreshed denial remains distinct from unavailability`() =
    useSimulator("EXPIRED_THEN_DENY") {
      val payment = reserveIntent()
      assertThat(
        payments.reserve(actor, payment.id, payment.version),
      ).isEqualTo(ReservationResult.Rejection.RISK_DENIED)
      assertThat(RiskTestWiring.calls.get()).isEqualTo(2)
      assertThat(hold(payment.id)).isNull()
      assertThat(usage()).isEmpty()
    }

  @Test
  fun `RA-36 lost commit response surfaces and exact replay discovers the single committed charge`() = useSimulator {
    val injected = AtomicBoolean()
    val listener = object : TransactionExecutionListener {
      override fun afterCommit(transaction: TransactionExecution, commitFailure: Throwable?) {
        if (transaction.transactionName == "internal-transfer" && injected.compareAndSet(false, true)) {
          throw TransactionSystemException("Synthetic lost commit response")
        }
      }
    }
    val command = transfer()
    val key = UUID.randomUUID()
    assertThatThrownBy { listen(listener) { transfers.execute(actor, command, key) } }
      .isInstanceOf(TransactionSystemException::class.java).hasMessage("Synthetic lost commit response")
    assertThat(RiskTestWiring.calls.get()).isEqualTo(1)
    assertThat(charges()).hasSize(1)
    val replay = transfers.execute(actor, command, key) as TransferResult.Completed
    assertThat(replay.replayed).isTrue()
    assertThat(RiskTestWiring.calls.get()).isEqualTo(1)
    assertThat(usage()).containsExactly(2_000L)
  }

  private fun raceDeadlock(command: TransferCommand, key: UUID, lock: Long): TransferResult =
    Executors.newSingleThreadExecutor().use { worker ->
      val pending = checkNotNull(
        tx.execute {
          jdbc.execute("set local deadlock_timeout = '10s'")
          jdbc.execute("set local statement_timeout = '15s'")
          jdbc.execute("select pg_advisory_xact_lock($lock)")
          val blocker = checkNotNull(jdbc.queryForObject("select pg_backend_pid()", Int::class.java))
          val result = worker.submit<TransferResult> { transfers.execute(actor, command, key) }
          awaitBlocked(blocker)
          jdbc.queryForList("select id from finops.account where id = ? for update", command.source.value)
          result
        },
      )
      pending.get(15, SECONDS)
    }

  private fun deadlockTrigger(command: TransferCommand, lock: Long, operation: () -> Unit) {
    observer.execute(
      """
      create function finops_risk.test_deadlock() returns trigger language plpgsql as '
      begin
        if exists (select 1 from finops.transfer where id = new.transfer_id
          and business_reference = ''${command.reference}'') then
          perform pg_advisory_xact_lock($lock);
        end if;
        return new;
      end';
      create trigger test_deadlock before insert on finops.outbox_event
        for each row execute function finops_risk.test_deadlock();
      """.trimIndent(),
    )
    try {
      operation()
    } finally {
      observer.execute("drop trigger test_deadlock on finops.outbox_event; drop function finops_risk.test_deadlock()")
    }
  }

  private fun stageSerializationFailure(reference: UUID, operation: () -> Unit) {
    observer.execute(
      """
      create sequence finops_risk.retry_serialization;
      create function finops_risk.test_serialization() returns trigger language plpgsql as '
      begin
        if exists (select 1 from finops.transfer where id = new.transfer_id and business_reference = ''$reference'')
          and nextval(''finops_risk.retry_serialization'') = 1 then
          raise exception ''Synthetic serialization failure'' using errcode = ''40001'';
        end if;
        return new;
      end';
      create trigger test_serialization before insert on finops.outbox_event
        for each row execute function finops_risk.test_serialization();
      """.trimIndent(),
    )
    try {
      operation()
    } finally {
      observer.execute(
        """
        drop trigger test_serialization on finops.outbox_event;
        drop function finops_risk.test_serialization();
        drop sequence finops_risk.retry_serialization;
        """.trimIndent(),
      )
    }
  }

  private fun assertClean() {
    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
    assertThat(TransactionSynchronizationManager.getResourceMap()).isEmpty()
  }
}
