package com.finops.payment

import com.finops.account.CustomerId
import com.finops.account.internal.AccountAction
import com.finops.ledger.FundingResult
import com.finops.ledger.PaymentEffect
import com.finops.ledger.ReservationResult
import com.finops.payment.internal.provider.SubmissionPin
import com.finops.payment.internal.provider.SubmissionStore
import com.finops.shared.Currency
import com.finops.shared.sqlState
import com.finops.transfer.TransferCommand
import com.finops.transfer.TransferResult
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate

internal class RiskAdmissionIntegrationTest : RiskAssessmentFixture() {
  @Autowired private lateinit var submissions: SubmissionStore

  @Test
  fun `RA-01 RA-02 RA-03 RA-04 both initiation paths share one inclusive daily budget`() = useSimulator {
    policy(3_000, 5_000)
    val command = transfer(amount = 3_000)
    val payment = reserveIntent()
    val completed = transfers.execute(actor, command, UUID.randomUUID()) as TransferResult.Completed
    assertThat(
      payments.reserve(actor, payment.id, payment.version),
    ).isInstanceOf(ReservationResult.Reserved::class.java)
    assertThat(usage()).containsExactly(5_000L)
    assertThat(charges().map { it["kind"] }).containsExactlyInAnyOrder("TRANSFER", "RESERVATION")
    assertThat(charges().map { it["amount_minor"] }).containsExactlyInAnyOrder(3_000L, 2_000L)
    assertFunds(command.source, 17_000, 17_000)
    assertFunds(payment.sourceAccount, 20_000, 18_000)
    assertThat(
      observer.queryForList(
        "select event_id from finops.outbox_event where transfer_id = ?",
        completed.transfer.id.value,
      ),
    ).hasSize(1)

    val other = CustomerId(UUID.randomUUID())
    val source = accounts.open(other, Currency.EUR).id
    accounts.transition(source, AccountAction.ACTIVATE)
    assertThat(ledger.fund(source, money(5_000), UUID.randomUUID())).isInstanceOf(FundingResult.Posted::class.java)
    val independent = TransferCommand(source, active(), money(1_000), UUID.randomUUID())
    assertThat(
      transfers.execute(other, independent, UUID.randomUUID()),
    ).isInstanceOf(TransferResult.Completed::class.java)
    assertThat(usage()).containsExactlyInAnyOrder(5_000L, 1_000L)
  }

  @Test
  fun `RA-05 RA-06 excess or unavailable policy leaves all usage and financial records intact`() = useSimulator {
    policy(3_000, 4_000)
    val tooLarge = transfer(amount = 3_001)
    assertThat(transfers.execute(actor, tooLarge, UUID.randomUUID())).isEqualTo(TransferResult.Rejection.LIMIT_EXCEEDED)
    val valid = transfer(amount = 3_000)
    transfers.execute(actor, valid, UUID.randomUUID())
    val daily = reserveIntent(1_001)
    val before = financial.capture()
    assertThat(payments.reserve(actor, daily.id, daily.version)).isEqualTo(ReservationResult.Rejection.LIMIT_EXCEEDED)
    assertThat(financial.capture()).isEqualTo(before)
    assertThat(hold(daily.id)).isNull()
    assertThat(usage()).containsExactly(3_000L)
    observer.update("delete from finops_risk.policy_head where currency = 'EUR'")
    assertThat(payments.reserve(actor, daily.id, daily.version)).isEqualTo(ReservationResult.Rejection.RISK_UNAVAILABLE)
    assertThat(usage()).containsExactly(3_000L)
  }

  @Test
  fun `RA-05 remaining capacity arithmetic cannot overflow a signed bigint`() = useSimulator {
    policy(Long.MAX_VALUE, Long.MAX_VALUE)
    observer.update(
      "insert into finops_risk.daily_usage values (?, 'EUR', '2035-09-10', ?)",
      actor.value,
      Long.MAX_VALUE - 1,
    )
    val excess = reserveIntent(2)
    assertThat(payments.reserve(actor, excess.id, excess.version)).isEqualTo(ReservationResult.Rejection.LIMIT_EXCEEDED)
    assertThat(hold(excess.id)).isNull()
    assertThat(charges()).isEmpty()
    val equality = reserveIntent(1)
    assertThat(
      payments.reserve(actor, equality.id, equality.version),
    ).isInstanceOf(ReservationResult.Reserved::class.java)
    assertThat(usage()).containsExactly(Long.MAX_VALUE)
  }

  @Test
  fun `RA-07 rollback after charge and outbox staging leaves no usage or replay binding`() = useSimulator {
    val command = transfer()
    val key = UUID.randomUUID()
    val before = financial.capture()
    observer.execute(
      """
      create function finops_risk.test_abort_outbox() returns trigger language plpgsql as $$
      begin raise exception 'Synthetic outbox rollback' using errcode = '23514'; end $$;
      create trigger test_abort_outbox after insert on finops.outbox_event
      for each row execute function finops_risk.test_abort_outbox()
      """.trimIndent(),
    )
    try {
      assertThat(catchThrowable { transfers.execute(actor, command, key) }?.sqlState()).isEqualTo("23514")
      assertThat(charges()).isEmpty()
      assertThat(usage()).isEmpty()
      assertThat(financial.capture()).isEqualTo(before)
    } finally {
      observer.execute(
        "drop trigger test_abort_outbox on finops.outbox_event; drop function finops_risk.test_abort_outbox()",
      )
    }
    val result = transfers.execute(actor, command, key) as TransferResult.Completed
    assertThat(result.replayed).isFalse()
    assertThat(charges()).hasSize(1)
  }

  @Test
  fun `RA-08 insufficient funds and duplicate reservation preserve success-only usage`() = useSimulator {
    val source = funded(1_000)
    val command = transfer(source, 2_000)
    val key = UUID.randomUUID()
    val payment = reserveIntent(2_000, source)
    assertThat(transfers.execute(actor, command, key)).isEqualTo(TransferResult.Rejection.INSUFFICIENT_FUNDS)
    assertThat(
      payments.reserve(actor, payment.id, payment.version),
    ).isEqualTo(ReservationResult.Rejection.INSUFFICIENT_FUNDS)
    assertThat(charges()).isEmpty()
    funded(2_000, source)
    val first = payments.reserve(actor, payment.id, payment.version)
    assertThat(first).isInstanceOf(ReservationResult.Reserved::class.java)
    val calls = RiskTestWiring.calls.get()
    assertThat(payments.reserve(actor, payment.id, payment.version)).isEqualTo(first)
    assertThat(RiskTestWiring.calls.get()).isEqualTo(calls)
    assertThat(usage()).containsExactly(2_000L)
  }

  @Test
  fun `RA-09 RA-10 RA-11 later payment and transfer effects preserve gross authorized usage`() = useSimulator {
    val cancelled = reserved()
    val rejected = observed(ProviderOutcome.REJECTED)
    val paid = settled()
    val transfer = transfers.execute(actor, transfer(), UUID.randomUUID()) as TransferResult.Completed
    val booked = charges()
    val aggregate = usage()
    val verified = storedConfirmation(paid)
    time(RISK_TEST_TIME.plus(Duration.ofDays(1)))
    assertThat(
      payments.cancel(actor, cancelled.id, cancelled.version),
    ).isInstanceOf(ReservationResult.Cancelled::class.java)
    assertThat(apply(rejected)).isEqualTo(PaymentEffect.Released)
    assertThat(
      settlement.reverse(paid.id, verified.reversalId, paid.version),
    ).isInstanceOf(PaymentEffect.Reversed::class.java)
    reverse(transfer.transfer.id)
    assertThat(charges()).isEqualTo(booked)
    assertThat(usage()).isEqualTo(aggregate)
    for (payment in listOf(cancelled, rejected, paid)) assertFunds(payment.sourceAccount, 10_000, 10_000)
  }

  @Test
  fun `RA-11 unresolved submission keeps its original charge and active hold`() = useSimulator {
    val payment = reserved()
    val pin = SubmissionPin(payment, UUID.randomUUID())
    assertThat(submissions.start(pin, payment.version, budget, budget)).isEqualTo("STARTED")
    assertThat(submissions.record(pin, PaymentObservation.Ambiguous(1), budget)).isEqualTo("RECORDED")
    assertThat(charges()).hasSize(1)
    assertFunds(payment.sourceAccount, 10_000, 2_000)
  }

  @Test
  fun `RA-26 RA-27 declined unavailable and malformed risk results create no financial effect`() {
    useSimulator {
      policy(10_000_000, 10_000_000)
      val source = funded(3_000_000)
      val command = transfer(source, 1_000_001)
      val payment = reserveIntent(1_000_001, source)
      assertThat(transfers.execute(actor, command, UUID.randomUUID())).isEqualTo(TransferResult.Rejection.RISK_DENIED)
      assertThat(
        payments.reserve(actor, payment.id, payment.version),
      ).isEqualTo(ReservationResult.Rejection.RISK_DENIED)
    }
    for (mode in listOf("MALFORMED", "TIMEOUT", "WRONG_COMMAND", "BAD_TAG")) {
      useSimulator(mode, if (mode == "TIMEOUT") Duration.ofMillis(250) else budget) {
        val payment = reserveIntent()
        assertThat(payments.reserve(actor, payment.id, payment.version))
          .isEqualTo(ReservationResult.Rejection.RISK_UNAVAILABLE)
        assertThat(hold(payment.id)).isNull()
      }
    }
    assertThat(charges()).isEmpty()
    assertThat(usage()).isEmpty()
  }

  @Test
  fun `RA-28 RA-30 exact replay bypasses risk changes while conflicts and privacy retain precedence`() = useSimulator {
    val command = transfer()
    val key = UUID.randomUUID()
    val completed = transfers.execute(actor, command, key) as TransferResult.Completed
    val before = charges()
    policy(1, 1)
    observer.queryForList("select finops_risk.change_key(?, true, null)", RISK_TEST_KEY)
    time(RISK_TEST_TIME.plus(Duration.ofDays(1)))
    RiskTestWiring.client = null
    val callCount = RiskTestWiring.calls.get()
    val replay = transfers.execute(actor, command, key) as TransferResult.Completed
    assertThat(replay.replayed).isTrue()
    assertReplay(completed, replay)
    assertThat(
      transfers.execute(actor, command, UUID.randomUUID()),
    ).isEqualTo(TransferResult.Rejection.CONFLICTING_REFERENCE)
    assertThat(transfers.execute(actor, command.copy(amount = money(1)), key))
      .isEqualTo(TransferResult.Rejection.IDEMPOTENCY_KEY_MISMATCH)
    assertThat(transfers.execute(CustomerId(UUID.randomUUID()), command, key))
      .isEqualTo(TransferResult.Rejection.SOURCE_NOT_FOUND)
    assertThat(RiskTestWiring.calls.get()).isEqualTo(callCount)
    assertThat(charges()).isEqualTo(before)
  }

  @Test
  fun `RA-29 RA-31 a blocked HTTP check holds no financial locks and a committed duplicate wins`() =
    useSimulator("BARRIER_BAD") { simulator ->
      val command = transfer()
      val key = UUID.randomUUID()
      Executors.newSingleThreadExecutor().use { worker ->
        val delayed = worker.submit<TransferResult> { transfers.execute(actor, command, key) }
        try {
          simulator.awaitRequest()
          assertUnlocked("select id from finops.account where id = ? for update", command.source.value)
          assertUnlocked(
            "select ledger_account_id from finops.ledger_account_balance where ledger_account_id = ? for update",
            liability(command.source),
          )
          assertThat(transfers.execute(actor, command, key)).isInstanceOf(TransferResult.Completed::class.java)
        } finally {
          simulator.proceed()
        }
        assertThat((delayed.get(8, SECONDS) as TransferResult.Completed).replayed).isTrue()
      }
      assertThat(charges()).hasSize(1)
    }

  @Test
  fun `RA-31 a reservation rechecks eligibility after the external decision`() =
    useSimulator("BARRIER_ALLOW") { simulator ->
      val payment = reserveIntent()
      Executors.newSingleThreadExecutor().use { worker ->
        val delayed = worker.submit<ReservationResult> { payments.reserve(actor, payment.id, payment.version) }
        try {
          simulator.awaitRequest()
          assertUnlocked("select id from finops.payment where id = ? for update", payment.id.value)
          accounts.transition(payment.sourceAccount, AccountAction.BLOCK)
        } finally {
          simulator.proceed()
        }
        assertThat(delayed.get(8, SECONDS)).isEqualTo(ReservationResult.Rejection.SOURCE_INELIGIBLE)
      }
      assertThat(charges()).isEmpty()
      assertThat(hold(payment.id)).isNull()
    }

  private fun assertUnlocked(sql: String, id: UUID) {
    independentConnection().use { connection ->
      connection.createStatement().use { it.execute("set lock_timeout = '500ms'") }
      val db = JdbcTemplate(org.springframework.jdbc.datasource.SingleConnectionDataSource(connection, true))
      assertThat(db.queryForList(sql, id)).hasSize(1)
    }
  }
}
