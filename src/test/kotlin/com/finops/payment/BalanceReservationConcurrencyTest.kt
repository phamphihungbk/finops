package com.finops.payment

import com.finops.ledger.ReservationResult
import com.finops.ledger.ReservationResult.Rejection
import com.finops.transfer.TransferResult
import com.finops.transfer.internal.ReversalResult
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class BalanceReservationConcurrencyTest : BalanceReservationFixture() {
  @Test
  fun `BR-16 two different holds contending for the same funds cannot overspend`() {
    val source = funded(10_000)
    val first = created(source, money(8_000))
    val second = created(source, money(5_000))
    val before = financial.capture()
    val (held, rejected) = inCommitOrder({ payments.reserve(actor, first.id, 0) }) {
      payments.reserve(actor, second.id, 0)
    }
    assertThat(held).isInstanceOf(ReservationResult.Reserved::class.java)
    assertThat(rejected).isEqualTo(Rejection.INSUFFICIENT_FUNDS)
    assertThat(hold(second.id)).isNull()
    assertThat(repository.find(second.id)).isEqualTo(second)
    assertThat(financial.capture()).isEqualTo(before)
    assertFunds(source, 10_000, 2_000)
  }

  @Test
  fun `BR-17 a hold and transfer respect each other in both commit orders`() {
    for (holdFirst in listOf(false, true)) {
      val source = funded(10_000)
      val destination = active()
      val payment = created(source, money(8_000))
      val before = financial.capture()
      val reserve = { payments.reserve(actor, payment.id, 0) }
      val transfer = { send(source, destination, 3_000) }
      if (holdFirst) {
        val (held, sent) = inCommitOrder(reserve, transfer)
        assertThat(held).isInstanceOf(ReservationResult.Reserved::class.java)
        assertThat(sent).isEqualTo(TransferResult.Rejection.INSUFFICIENT_FUNDS)
        assertThat(financial.capture()).isEqualTo(before)
        assertFunds(source, 10_000, 2_000)
        assertFunds(destination, 0, 0)
      } else {
        val (sent, held) = inCommitOrder(transfer, reserve)
        assertThat(sent).isInstanceOf(TransferResult.Completed::class.java)
        assertThat(held).isEqualTo(Rejection.INSUFFICIENT_FUNDS)
        assertThat(repository.find(payment.id)).isEqualTo(payment)
        assertThat(hold(payment.id)).isNull()
        val after = financial.capture()
        after.assertHistoryPreserved(before)
        assertThat(after.transfers).hasSize(before.transfers.size + 1)
        assertThat(after.events).hasSize(before.events.size + 1)
        assertFunds(source, 7_000, 7_000)
        assertFunds(destination, 3_000, 3_000)
      }
    }
  }

  @Test
  fun `BR-18 a hold and reversal respect each other in both commit orders`() {
    for (holdFirst in listOf(false, true)) {
      val sender = funded(10_000)
      val recipient = active()
      val transfer = send(sender, recipient, 10_000) as TransferResult.Completed
      val payment = created(recipient, money(8_000))
      val before = financial.capture()
      val reserve = { payments.reserve(actor, payment.id, 0) }
      val reversal = { reverse(transfer.transfer.id) }
      if (holdFirst) {
        val (held, reversed) = inCommitOrder(reserve, reversal)
        assertThat(held).isInstanceOf(ReservationResult.Reserved::class.java)
        assertThat(reversed).isEqualTo(ReversalResult.Rejected.INSUFFICIENT_FUNDS)
        assertThat(financial.capture()).isEqualTo(before)
        assertFunds(recipient, 10_000, 2_000)
        assertFunds(sender, 0, 0)
      } else {
        val (reversed, held) = inCommitOrder(reversal, reserve)
        assertThat(reversed).isInstanceOf(ReversalResult.Completed::class.java)
        assertThat(held).isEqualTo(Rejection.INSUFFICIENT_FUNDS)
        assertThat(repository.find(payment.id)).isEqualTo(payment)
        val after = financial.capture()
        after.assertHistoryPreserved(before)
        assertThat(after.reversals).hasSize(before.reversals.size + 1)
        assertThat(after.events).isEqualTo(before.events)
        assertFunds(recipient, 0, 0)
        assertFunds(sender, 10_000, 10_000)
      }
    }
  }

  @Test
  fun `BR-19 exact available funds are spendable while recipient bounds use booked funds`() {
    val source = funded(10_000)
    val payment = created(source, money(8_000))
    payments.reserve(actor, payment.id, 0)
    assertThat(send(source, active(), 2_000)).isInstanceOf(TransferResult.Completed::class.java)
    assertFunds(source, 8_000, 0)
    // Use a near-limit projection fixture without a second max-value funding which could overflow pooled cash.
    val recipient = funded(1000)
    jdbc.update(
      "update finops.ledger_account_balance set booked_minor = ? where ledger_account_id = ?",
      Long.MAX_VALUE,
      liability(recipient),
    )
    try {
      val hold = created(recipient, money(800))
      payments.reserve(actor, hold.id, 0)
      val sender = funded(100)
      val before = financial.capture()
      assertThat(send(sender, recipient, 1)).isEqualTo(TransferResult.Rejection.BALANCE_LIMIT)
      assertThat(financial.capture()).isEqualTo(before)
    } finally {
      jdbc.update(
        "update finops.ledger_account_balance set booked_minor = 1000 where ledger_account_id = ?",
        liability(recipient),
      )
    }
    assertFunds(recipient, 1000, 200)
  }
}
