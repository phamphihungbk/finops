package com.finops.payment

import com.finops.account.internal.AccountAction
import com.finops.ledger.PaymentEffect
import com.finops.ledger.PaymentEffect.Rejection
import com.finops.payment.internal.PaymentTransition
import com.finops.shared.sqlState
import com.finops.transfer.TransferResult
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test

internal class PaymentSettlementIntegrationTest : SettlementFixture() {
  @Test
  fun `PS-02 PS-04 terminal evidence commits separately and exact success settles both legs and full hold`() {
    val payment = observed(ProviderOutcome.SUCCEEDED)
    val before = financial.capture()
    assertThat(payment.lifecycle).isEqualTo(PaymentLifecycle.SUBMISSION_STARTED)
    assertThat(hold(payment.id)).containsEntry("status", "ACTIVE")
    assertFunds(payment.sourceAccount, 10_000, 2000)
    val settled = apply(payment) as PaymentEffect.Settled
    assertThat(reload(payment).providerEvidence).isEqualTo(payment.providerEvidence)
    assertThat(reload(payment).lifecycle).isEqualTo(PaymentLifecycle.SETTLED)
    assertThat(hold(payment.id)).containsEntry("status", "CONSUMED")
      .containsEntry("consumption_journal_id", settled.journal.value)
    val after = financial.capture()
    after.assertHistoryPreserved(before)
    assertThat(after.journals).hasSize(before.journals.size + 1)
    assertThat(after.events).isEqualTo(before.events)
    assertFunds(payment.sourceAccount, 2000, 2000)
  }

  @Test
  fun `PS-03 PS-05 pending ambiguous and mismatched evidence cannot settle a held payment`() {
    val payment = observed(ProviderOutcome.PENDING)
    val before = financial.capture()
    val wrong = evidence(payment, 2, ProviderOutcome.SUCCEEDED)
    for (money in listOf(money(7999), com.finops.shared.Money.ofMinorUnits(8000, com.finops.shared.Currency.JPY))) {
      assertThat(
        transitions.record(payment.id, payment.version, wrong.copy(intent = payment.intent.copy(amount = money))),
      )
        .isEqualTo(PaymentTransition.Rejection.INTENT_MISMATCH)
    }
    assertThat(transitions.record(payment.id, payment.version, PaymentObservation.Ambiguous(1)))
      .isEqualTo(PaymentTransition.Recorded)
    assertThat(apply(reload(payment))).isEqualTo(Rejection.INELIGIBLE)
    assertThat(settlement.apply(payment.id, ProviderRequestId(UUID.randomUUID()), 1, payment.version))
      .isEqualTo(Rejection.EVIDENCE_MISMATCH)
    assertThat(hold(payment.id)).containsEntry("status", "ACTIVE")
    assertThat(financial.capture()).isEqualTo(before)
  }

  @Test
  fun `PS-06 PS-09 apply on a blocked source preserves the block and release does not post`() {
    for (outcome in listOf(ProviderOutcome.SUCCEEDED, ProviderOutcome.REJECTED)) {
      val payment = observed(outcome)
      accounts.transition(payment.sourceAccount, AccountAction.BLOCK)
      val before = financial.capture()
      val result = apply(payment)
      if (outcome == ProviderOutcome.REJECTED) {
        assertThat(result).isEqualTo(PaymentEffect.Released)
        assertThat(reload(payment).lifecycle).isEqualTo(PaymentLifecycle.REJECTED)
        assertThat(hold(payment.id)).containsEntry("status", "RELEASED")
        assertThat(financial.capture()).isEqualTo(before)
        assertFunds(payment.sourceAccount, 10_000, 10_000)
      } else {
        assertThat(result).isInstanceOf(PaymentEffect.Settled::class.java)
        assertFunds(payment.sourceAccount, 2000, 2000)
      }
      assertThat(accounts.findOwned(payment.sourceAccount, actor)?.status?.name).isEqualTo("BLOCKED")
    }
  }

  @Test
  fun `PS-07 PS-10 partial success and rejection writes roll back with original evidence`() {
    for (outcome in listOf(ProviderOutcome.SUCCEEDED, ProviderOutcome.REJECTED)) {
      val payment = observed(outcome)
      val before = financial.capture()
      val priorHold = hold(payment.id)
      withPaymentWriteFailure(payment, "23514", "after") {
        assertThat(catchThrowable { apply(payment) }?.sqlState()).isEqualTo("23514")
      }
      assertThat(reload(payment)).isEqualTo(payment)
      assertThat(hold(payment.id)).isEqualTo(priorHold)
      assertThat(financial.capture()).isEqualTo(before)
      assertThat(apply(payment)).isNotInstanceOf(Rejection::class.java)
    }
  }

  @Test
  fun `PS-08 settlement and ordinary debit preserve other active holds in both commit orders`() {
    for (settleFirst in listOf(false, true)) {
      val payment = observed(ProviderOutcome.SUCCEEDED)
      val destination = active()
      val second = created(payment.sourceAccount, money(1000))
      payments.reserve(actor, second.id, 0)
      val settle = { apply(payment) }
      val spend = { send(payment.sourceAccount, destination, 1000) }
      val moved = if (settleFirst) inCommitOrder(settle, spend).second else inCommitOrder(spend, settle).first
      assertThat(moved).isInstanceOf(TransferResult.Completed::class.java)
      assertFunds(payment.sourceAccount, 1000, 0)
      assertThat(hold(second.id)).containsEntry("status", "ACTIVE")
    }
  }

  @Test
  fun `PS-11 PS-12 PS-13 duplicate outcomes return original results after concurrent apply and reversal`() {
    for (outcome in listOf(ProviderOutcome.SUCCEEDED, ProviderOutcome.REJECTED)) {
      val payment = observed(outcome)
      assertThat(apply(payment, 0)).isEqualTo(Rejection.STALE_VERSION)
      val (first, duplicate) = inCommitOrder({ apply(payment) }) { apply(payment) }
      assertThat(first).isEqualTo(duplicate).isNotInstanceOf(Rejection::class.java)
      assertThat(reload(payment).version).isEqualTo(payment.version + 1)
      if (outcome == ProviderOutcome.SUCCEEDED) {
        val settled = reload(payment)
        val evidence = storedConfirmation(settled)
        assertThat(settlement.reverse(settled.id, evidence.reversalId, settled.version))
          .isInstanceOf(PaymentEffect.Reversed::class.java)
      }
      val committed = row(payment.id)
      assertThat(apply(payment, 0)).isEqualTo(first)
      assertThat(apply(payment, 0, revision = 2)).isEqualTo(Rejection.EVIDENCE_MISMATCH)
      assertThat(row(payment.id)).isEqualTo(committed)
    }
  }
}
