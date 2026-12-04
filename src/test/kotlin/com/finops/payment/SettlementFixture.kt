package com.finops.payment

import com.finops.ledger.LedgerPaymentEffects
import com.finops.ledger.PaymentEffect
import com.finops.ledger.ReservationResult
import com.finops.payment.internal.PaymentTransition
import com.finops.payment.internal.ProviderReversalConfirmation
import com.finops.payment.internal.provider.SubmissionPin
import com.finops.payment.internal.provider.SubmissionStore
import com.finops.payment.internal.settlement.PaymentSettlementService
import com.finops.payment.internal.settlement.ReversalConfirmationStore
import java.time.Duration
import java.util.UUID
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest(properties = ["finops.payment.settlement.enabled=true"])
internal abstract class SettlementFixture : BalanceReservationFixture() {
  @Autowired protected lateinit var settlement: PaymentSettlementService

  @Autowired protected lateinit var confirmation: ReversalConfirmationStore

  @Autowired protected lateinit var ledgerEffects: LedgerPaymentEffects

  @Autowired private lateinit var submissions: SubmissionStore

  protected val budget: Duration = Duration.ofSeconds(3)

  protected fun reserved(): PaymentIntent {
    val payment = created(funded(10_000), money(8000))
    check(payments.reserve(actor, payment.id, 0) is ReservationResult.Reserved)
    return reload(payment)
  }

  protected fun observed(outcome: ProviderOutcome, instance: UUID = UUID.randomUUID()) =
    withEvidence(reserved(), outcome, instance)

  protected fun withEvidence(payment: PaymentIntent, outcome: ProviderOutcome, instance: UUID): PaymentIntent {
    check(submissions.start(SubmissionPin(payment, instance), payment.version, budget) == "STARTED")
    check(
      transitions.record(payment.id, payment.version + 1, evidence(payment, 1, outcome)) == PaymentTransition.Recorded,
    )
    return reload(payment)
  }

  protected fun apply(payment: PaymentIntent, version: Long = payment.version, revision: Long = 1): PaymentEffect =
    settlement.apply(payment.id, payment.providerRequestId, revision, version)

  protected fun settled(instance: UUID = UUID.randomUUID()): PaymentIntent {
    val payment = observed(ProviderOutcome.SUCCEEDED, instance)
    check(apply(payment) is PaymentEffect.Settled)
    return reload(payment)
  }

  protected fun confirmationFor(payment: PaymentIntent, id: UUID = UUID.randomUUID()) =
    ProviderReversalConfirmation(id, payment.providerRequestId, payment.intent.amount)

  protected fun storedConfirmation(payment: PaymentIntent): ProviderReversalConfirmation =
    confirmationFor(payment).also {
      check(confirmation.record(payment.id, instance(payment), it, budget) == "RECORDED")
    }

  protected fun instance(payment: PaymentIntent) = row(payment.id)["simulator_instance_id"] as UUID

  protected fun reload(payment: PaymentIntent) = checkNotNull(repository.find(payment.id))

  protected fun assertStoredReversal(payment: PaymentIntent) = observer.queryForMap(
    "select * from finops.payment_reversal_confirmation where payment_id = ?",
    payment.id.value,
  )
}
