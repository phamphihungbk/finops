package com.finops.payment

import com.finops.account.internal.AccountAction
import com.finops.ledger.PaymentEffect
import com.finops.ledger.PaymentEffect.Rejection
import com.finops.shared.sqlState
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test

internal class PaymentReversalIntegrationTest : SettlementFixture() {
  @Test
  fun `PS-18 confirmation UUIDs permanently bind one payment and conflicting details fail`() {
    val first = settled()
    val second = settled()
    val verified = storedConfirmation(first)
    val committed = assertStoredReversal(first)
    assertThat(confirmation.record(first.id, instance(first), verified, budget)).isEqualTo("ALREADY_RECORDED")
    assertThat(confirmation.record(first.id, instance(first), confirmationFor(first), budget)).isEqualTo("CONFLICT")
    assertThat(confirmation.record(second.id, instance(second), confirmationFor(second, verified.reversalId), budget))
      .isEqualTo("CONFLICT")
    val incorrect = verified.copy(amount = money(7999))
    assertThat(confirmation.record(first.id, instance(first), incorrect, budget)).isEqualTo("CONFLICT")
    assertThat(assertStoredReversal(first)).isEqualTo(committed)
  }

  @Test
  fun `PS-20 PS-21 exact inverse restores blocked customer funds and retains the original journal and hold`() {
    val payment = settled()
    val hold = hold(payment.id)
    accounts.transition(payment.sourceAccount, AccountAction.BLOCK)
    val booked = financial.capture()
    val verified = storedConfirmation(payment)
    val reversal = settlement.reverse(payment.id, verified.reversalId, payment.version) as PaymentEffect.Reversed
    val current = financial.capture()
    current.assertHistoryPreserved(booked)
    assertThat(current.journals).hasSize(booked.journals.size + 1)
    assertThat(reload(payment).lifecycle).isEqualTo(PaymentLifecycle.REVERSED)
    assertThat(reload(payment).providerEvidence).isEqualTo(payment.providerEvidence)
    assertThat(hold(payment.id)).isEqualTo(hold)
    assertThat(accounts.findOwned(payment.sourceAccount, actor)?.status?.name).isEqualTo("BLOCKED")
    assertInverse(hold?.get("consumption_journal_id") as UUID, reversal.journal.value)
    assertFunds(payment.sourceAccount, 10_000, 10_000)
  }

  @Test
  fun `PS-22 either balance range failure rolls back reversal and preserves the verified confirmation`() {
    val payment = settled()
    val evidence = storedConfirmation(payment)
    val saved = assertStoredReversal(payment)
    for (account in listOf(liability(payment.sourceAccount), SIMULATION_CASH_ID)) {
      val old = checkNotNull(
        jdbc.queryForObject(
          "select booked_minor from finops.ledger_account_balance where ledger_account_id = ?",
          Long::class.java,
          account,
        ),
      )
      jdbc.update(
        "update finops.ledger_account_balance set booked_minor = ? where ledger_account_id = ?",
        Long.MAX_VALUE,
        account,
      )
      try {
        val before = financial.capture()
        assertThat(
          settlement.reverse(payment.id, evidence.reversalId, payment.version),
        ).isEqualTo(Rejection.BALANCE_RANGE)
        assertThat(financial.capture()).isEqualTo(before)
        assertThat(reload(payment)).isEqualTo(payment)
        assertThat(assertStoredReversal(payment)).isEqualTo(saved)
      } finally {
        jdbc.update(
          "update finops.ledger_account_balance set booked_minor = ? where ledger_account_id = ?",
          old,
          account,
        )
      }
    }
    assertThat(
      settlement.reverse(payment.id, evidence.reversalId, payment.version),
    ).isInstanceOf(PaymentEffect.Reversed::class.java)
    assertFunds(payment.sourceAccount, 10_000, 10_000)
  }

  @Test
  fun `PS-16 PS-23 PS-24 only one reversal commits and exact retries beat a stale version`() {
    val reserved = reserved()
    assertThat(
      settlement.reverse(reserved.id, UUID.randomUUID(), reserved.version),
    ).isEqualTo(Rejection.EVIDENCE_MISMATCH)
    val payment = settled()
    val verified = storedConfirmation(payment)
    assertThat(settlement.reverse(payment.id, verified.reversalId, 0)).isEqualTo(Rejection.STALE_VERSION)
    val reverse = { settlement.reverse(payment.id, verified.reversalId, payment.version) }
    val (first, retry) = inCommitOrder(reverse, reverse)
    assertThat(first).isInstanceOf(PaymentEffect.Reversed::class.java).isEqualTo(retry)
    assertThat(settlement.reverse(payment.id, verified.reversalId, 0)).isEqualTo(first)
    assertThat(
      settlement.reverse(payment.id, UUID.randomUUID(), payment.version),
    ).isEqualTo(Rejection.EVIDENCE_MISMATCH)
    assertThat(reload(payment).version).isEqualTo(payment.version + 1)
  }

  @Test
  fun `PS-25 reversal write failure rolls back financial effect but retains confirmation`() {
    val payment = settled()
    val verified = storedConfirmation(payment)
    val saved = assertStoredReversal(payment)
    val before = financial.capture()
    withPaymentWriteFailure(payment, "23514", "after") {
      val failure = catchThrowable { settlement.reverse(payment.id, verified.reversalId, payment.version) }
      assertThat(failure?.sqlState()).isEqualTo("23514")
    }
    assertThat(financial.capture()).isEqualTo(before)
    assertThat(reload(payment)).isEqualTo(payment)
    assertThat(assertStoredReversal(payment)).isEqualTo(saved)
  }

  private fun assertInverse(settlement: UUID, reversal: UUID) {
    val query = """
      select ledger_account_id, direction, amount_minor, currency from finops.ledger_posting
      where journal_entry_id = ? order by line_number
    """.trimIndent()
    val prior = jdbc.queryForList(query, settlement)
    val inverse = jdbc.queryForList(query, reversal)
    assertThat(prior).hasSize(2)
    assertThat(inverse).containsExactlyElementsOf(
      prior.map {
        it + ("direction" to if (it["direction"] == "DEBIT") "CREDIT" else "DEBIT")
      },
    )
  }
}

internal val SIMULATION_CASH_ID: UUID = UUID.fromString("00000000-0000-4000-8000-000000000001")
