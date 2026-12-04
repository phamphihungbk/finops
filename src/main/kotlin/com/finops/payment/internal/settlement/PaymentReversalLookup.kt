package com.finops.payment.internal.settlement

import com.finops.payment.PaymentId
import com.finops.payment.internal.ProviderReversalConfirmation
import com.finops.payment.internal.provider.HttpFailure
import com.finops.payment.internal.provider.ProviderSettings
import com.finops.payment.internal.provider.SimulatorHttpClient
import com.finops.payment.internal.provider.SimulatorReply
import org.springframework.transaction.support.TransactionSynchronizationManager

internal sealed interface ReversalLookupResult {
  data class Confirmed(val evidence: ProviderReversalConfirmation) : ReversalLookupResult
  data class ProviderFailure(val failure: HttpFailure) : ReversalLookupResult
  enum class Rejection : ReversalLookupResult { INELIGIBLE, UNAVAILABLE, CONFLICT }
}

internal class PaymentReversalLookup(
  private val settings: ProviderSettings,
  private val client: SimulatorHttpClient,
  private val store: ReversalConfirmationStore,
) {
  fun lookup(id: PaymentId): ReversalLookupResult {
    check(
      !TransactionSynchronizationManager.isActualTransactionActive() &&
        TransactionSynchronizationManager.getResourceMap().isEmpty(),
    ) {
      "Provider lookup requires no ambient transaction"
    }
    val payment = store.settled(id) ?: return ReversalLookupResult.Rejection.INELIGIBLE
    val reply = client.reversal(payment.instance, payment.request, payment.amount, settings.attempt)
    return when (reply) {
      is SimulatorReply.Received -> record(id, payment, reply)
      is SimulatorReply.Failed -> {
        if (reply.interrupted) Thread.currentThread().interrupt()
        ReversalLookupResult.ProviderFailure(reply.failure)
      }
    }
  }

  private fun record(
    id: PaymentId,
    payment: SettledPayment,
    reply: SimulatorReply.Received<ProviderReversalConfirmation?>,
  ): ReversalLookupResult = try {
    val evidence = reply.value
    if (evidence == null) {
      ReversalLookupResult.Rejection.UNAVAILABLE
    } else {
      when (val result = store.record(id, payment.instance, evidence, settings.evidenceTimeout)) {
        "RECORDED", "ALREADY_RECORDED" -> ReversalLookupResult.Confirmed(evidence)
        else -> ReversalLookupResult.Rejection.valueOf(result)
      }
    }
  } finally {
    if (reply.interrupted) Thread.currentThread().interrupt()
  }
}
