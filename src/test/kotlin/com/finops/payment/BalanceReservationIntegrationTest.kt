package com.finops.payment

import com.finops.account.CustomerId
import com.finops.account.internal.AccountAction
import com.finops.ledger.FundingResult
import com.finops.ledger.ReservationResult
import com.finops.ledger.ReservationResult.Rejection
import com.finops.ledger.internal.AccountBalanceController
import com.finops.ledger.internal.AccountBalanceResponse
import com.finops.ledger.internal.BalanceIntegrityException
import com.finops.payment.internal.PaymentTransition
import com.finops.shared.sqlState
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.oauth2.jwt.Jwt

internal class BalanceReservationIntegrationTest : BalanceReservationFixture() {
  @Autowired private lateinit var balanceController: AccountBalanceController

  @Test
  fun `BR-01 reserve atomically returns one exact hold without posting or changing evidence`() {
    val source = funded(10_000)
    val payment = created(source, money(8_000))
    val before = financial.capture()
    val result = payments.reserve(actor, payment.id, 0) as ReservationResult.Reserved
    val updated = checkNotNull(repository.find(payment.id))
    assertThat(
      updated,
    ).isEqualTo(payment.copy(lifecycle = PaymentLifecycle.RESERVED, version = 1, updatedAt = updated.updatedAt))
    assertThat(result.hold.paymentId).isEqualTo(payment.id.value)
    assertThat(result.hold.amount).isEqualTo(payment.intent.amount)
    assertThat(hold(payment.id)).containsEntry("status", "ACTIVE")
    assertThat(financial.capture()).isEqualTo(before)
    assertFunds(source, 10_000, 2_000)
  }

  @Test
  fun `BR-02 BR-05 ownership precedes duplicate disclosure and version checks govern mutations`() {
    val payment = created(funded(1000))
    val stranger = CustomerId(UUID.randomUUID())
    val missing = PaymentId(UUID.randomUUID())
    val before = row(payment.id)
    assertThat(payments.reserve(actor, missing, 0)).isEqualTo(Rejection.SOURCE_UNAVAILABLE)
    assertThat(payments.cancel(actor, missing, 0)).isEqualTo(Rejection.SOURCE_UNAVAILABLE)
    assertThat(payments.reserve(stranger, payment.id, 1)).isEqualTo(Rejection.SOURCE_UNAVAILABLE)
    assertThat(payments.reserve(actor, payment.id, 1)).isEqualTo(Rejection.STALE_VERSION)
    assertThat(row(payment.id)).isEqualTo(before)
    assertThat(hold(payment.id)).isNull()
    payments.reserve(actor, payment.id, 0)
    val reserved = row(payment.id)
    val hold = hold(payment.id)
    assertThat(payments.reserve(stranger, payment.id, 0)).isEqualTo(Rejection.SOURCE_UNAVAILABLE)
    assertThat(payments.cancel(stranger, payment.id, 0)).isEqualTo(Rejection.SOURCE_UNAVAILABLE)
    assertThat(payments.cancel(actor, payment.id, 0)).isEqualTo(Rejection.STALE_VERSION)
    assertThat(row(payment.id)).isEqualTo(reserved)
    assertThat(hold(payment.id)).isEqualTo(hold)
    payments.cancel(actor, payment.id, 1)
    assertThat(payments.cancel(stranger, payment.id, 1)).isEqualTo(Rejection.SOURCE_UNAVAILABLE)
  }

  @Test
  fun `BR-03 reserve rechecks status after a blocking writer commits`() {
    val source = funded(1000)
    val payment = created(source)
    val first = { accounts.transition(source, AccountAction.BLOCK) }
    val (_, result) = inCommitOrder(first) { payments.reserve(actor, payment.id, 0) }
    assertThat(result).isEqualTo(Rejection.SOURCE_INELIGIBLE)
    assertThat(repository.find(payment.id)).isEqualTo(payment)
    assertThat(hold(payment.id)).isNull()
  }

  @Test
  fun `BR-04 BR-15 an unfunded account reads zero and the same intent can recheck funds after funding`() {
    val source = active()
    val payment = created(source)
    assertFunds(source, 0, 0)
    assertThat(payments.reserve(actor, payment.id, 0)).isEqualTo(Rejection.INSUFFICIENT_FUNDS)
    assertThat(repository.find(payment.id)).isEqualTo(payment)
    assertThat(hold(payment.id)).isNull()
    assertThat(ledger.fund(source, amount, UUID.randomUUID())).isInstanceOf(FundingResult.Posted::class.java)
    assertThat(payments.reserve(actor, payment.id, 0)).isInstanceOf(ReservationResult.Reserved::class.java)
    assertFunds(source, amount.minorUnits, 0)
    assertThat(balances.findOwned(source, CustomerId(UUID.randomUUID()))).isNull()
  }

  @Test
  fun `BR-15 balance response excludes released holds and refuses a missing booked projection`() {
    val source = funded(1000)
    val released = created(source, money(200))
    val active = created(source, money(350))
    payments.reserve(actor, released.id, 0)
    payments.cancel(actor, released.id, 1)
    payments.reserve(actor, active.id, 0)
    val principal = Jwt.withTokenValue("fixture").header("alg", "none").subject(actor.value.toString()).build()
    assertThat(balanceController.get(principal, source.value).body)
      .isEqualTo(AccountBalanceResponse(source.value, "EUR", "10.00", "6.50"))
    assertFunds(source, 1000, 650)
    val projection = liability(source)
    tx.executeWithoutResult { status ->
      jdbc.update("delete from finops.ledger_account_balance where ledger_account_id = ?", projection)
      assertThat(
        catchThrowable {
          balances.findOwned(source, actor)
        },
      ).isInstanceOf(BalanceIntegrityException::class.java)
      status.setRollbackOnly()
    }
    assertFunds(source, 1000, 650)
  }

  @Test
  fun `BR-06 BR-07 duplicate concurrent reserve and a stale retry after blocking return the same hold`() {
    val source = funded(1000)
    val payment = created(source)
    val reserve = { payments.reserve(actor, payment.id, 0) }
    val (first, duplicate) = inCommitOrder(reserve, reserve)
    assertThat(first).isInstanceOf(ReservationResult.Reserved::class.java).isEqualTo(duplicate)
    val reserved = row(payment.id)
    val held = hold(payment.id)
    assertThat(reserved).containsEntry("version", 1L)
    accounts.transition(source, AccountAction.BLOCK)
    assertThat(reserve()).isEqualTo(first)
    assertThat(row(payment.id)).isEqualTo(reserved)
    assertThat(hold(payment.id)).isEqualTo(held)
  }

  @Test
  fun `BR-08 BR-14 provisional hold and payment changes roll back together`() {
    val source = funded(1000)
    val payment = created(source)
    for (timing in listOf("before", "after")) {
      withPaymentWriteFailure(payment, "23514", timing) {
        assertThat(catchThrowable { payments.reserve(actor, payment.id, 0) }?.sqlState()).isEqualTo("23514")
      }
      assertThat(repository.find(payment.id)).isEqualTo(payment)
      assertThat(hold(payment.id)).isNull()
      assertFunds(source, 1000, 1000)
    }
    assertThat(payments.reserve(actor, payment.id, 0)).isInstanceOf(ReservationResult.Reserved::class.java)
    val reserved = row(payment.id)
    val activeHold = hold(payment.id)
    withPaymentWriteFailure(payment, "23514", "after") {
      assertThat(catchThrowable { payments.cancel(actor, payment.id, 1) }?.sqlState()).isEqualTo("23514")
    }
    assertThat(row(payment.id)).isEqualTo(reserved)
    assertThat(hold(payment.id)).isEqualTo(activeHold)
    assertFunds(source, 1000, 575)
  }

  @Test
  fun `BR-09 BR-10 BR-11 cancellation works on active and blocked accounts and cannot be undone by retry`() {
    for (blocked in listOf(false, true)) {
      val source = funded(1000)
      val payment = created(source)
      payments.reserve(actor, payment.id, 0)
      if (blocked) accounts.transition(source, AccountAction.BLOCK)
      val cancel = { payments.cancel(actor, payment.id, 1) }
      val (first, retry) = inCommitOrder(cancel, cancel)
      assertThat(first).isInstanceOf(ReservationResult.Cancelled::class.java).isEqualTo(retry)
      val cancelled = row(payment.id)
      val released = hold(payment.id)
      assertThat(cancelled).containsEntry("lifecycle", "CANCELLED").containsEntry("version", 2L)
      assertThat(released).containsEntry("status", "RELEASED")
      assertThat(cancel()).isEqualTo(first)
      for (version in listOf(0L, 2L)) {
        assertThat(payments.reserve(actor, payment.id, version)).isEqualTo(Rejection.ILLEGAL_TRANSITION)
      }
      assertThat(row(payment.id)).isEqualTo(cancelled)
      assertThat(hold(payment.id)).isEqualTo(released)
      assertFunds(source, 1000, 1000)
      val next = created(source)
      if (blocked) {
        assertThat(payments.reserve(actor, next.id, 0)).isEqualTo(Rejection.SOURCE_INELIGIBLE)
        accounts.transition(source, AccountAction.UNBLOCK)
      }
      assertThat(payments.reserve(actor, next.id, 0)).isInstanceOf(ReservationResult.Reserved::class.java)
    }
  }

  @Test
  fun `BR-12 BR-13 cancellation outside reserved is rejected and evidence and elapsed time leave funds held`() {
    val unreserved = created()
    assertThat(payments.cancel(actor, unreserved.id, 0)).isEqualTo(Rejection.ILLEGAL_TRANSITION)
    assertThat(repository.find(unreserved.id)).isEqualTo(unreserved)
    for (terminal in listOf(ProviderOutcome.SUCCEEDED, ProviderOutcome.REJECTED)) {
      val payment = submitted()
      val activeHold = hold(payment.id)
      assertThat(payments.cancel(actor, payment.id, 0)).isEqualTo(Rejection.ILLEGAL_TRANSITION)
      assertThat(payments.reserve(actor, payment.id, 0)).isEqualTo(Rejection.ILLEGAL_TRANSITION)
      assertThat(transitions.record(payment.id, 0, evidence(payment, 1, ProviderOutcome.PENDING)))
        .isEqualTo(PaymentTransition.Recorded)
      assertThat(transitions.record(payment.id, 1, PaymentObservation.Ambiguous(1)))
        .isEqualTo(PaymentTransition.Recorded)
      assertThat(
        transitions.record(payment.id, 2, evidence(payment, 2, terminal)),
      ).isEqualTo(PaymentTransition.Recorded)
      assertThat(repository.find(payment.id)?.lifecycle).isEqualTo(PaymentLifecycle.SUBMISSION_STARTED)
      assertThat(hold(payment.id)).isEqualTo(activeHold)
      assertFunds(payment.sourceAccount, 425, 0)
    }
  }
}
