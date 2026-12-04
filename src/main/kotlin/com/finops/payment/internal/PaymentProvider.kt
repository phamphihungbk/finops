package com.finops.payment.internal

import com.finops.payment.PaymentObservation
import com.finops.payment.ProviderIntent
import com.finops.payment.ProviderRequestId
import com.finops.shared.Money
import java.util.UUID

internal interface PaymentProvider {
  fun submit(requestId: ProviderRequestId, intent: ProviderIntent): ProviderSubmission

  fun status(requestId: ProviderRequestId): ProviderStatus

  fun reversal(requestId: ProviderRequestId): ProviderReversalConfirmation? = null
}

internal sealed interface ProviderSubmission {
  data class Confirmed(val snapshot: PaymentObservation.Snapshot) : ProviderSubmission
  data object Ambiguous : ProviderSubmission
  data object IntentConflict : ProviderSubmission
}

internal sealed interface ProviderStatus {
  data class Found(val snapshot: PaymentObservation.Snapshot) : ProviderStatus
  data object NotExecuted : ProviderStatus
}

internal data class ProviderReversalConfirmation(
  val reversalId: UUID,
  val requestId: ProviderRequestId,
  val amount: Money,
) {
  init {
    require(amount.isPositive)
  }
}
