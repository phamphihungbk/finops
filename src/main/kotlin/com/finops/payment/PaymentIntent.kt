package com.finops.payment

import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.shared.Money
import java.time.Instant
import java.util.UUID

@JvmInline
value class PaymentId(val value: UUID)

@JvmInline
value class ProviderRequestId(val value: UUID)

enum class PaymentLifecycle { CREATED, RESERVED, CANCELLED, SUBMISSION_STARTED, SETTLED, REJECTED, REVERSED }

enum class ProviderOutcome { PENDING, SUCCEEDED, REJECTED }

data class ProviderIntent(val beneficiaryReference: String, val amount: Money) {
  init {
    require(isValidBeneficiary(beneficiaryReference)) { "Invalid beneficiary reference" }
    require(amount.isPositive) { "Payment amount must be positive" }
  }
}

sealed interface PaymentObservation {
  data class Snapshot(
    val requestId: ProviderRequestId,
    val revision: Long,
    val intent: ProviderIntent,
    val outcome: ProviderOutcome,
  ) : PaymentObservation {
    init {
      require(revision > 0) { "Provider revision must be positive" }
    }
  }

  data class Ambiguous(val attempt: Long) : PaymentObservation {
    init {
      require(attempt > 0) { "Submission attempt must be positive" }
    }
  }
}

@ConsistentCopyVisibility
data class PaymentIntent internal constructor(
  val id: PaymentId,
  val providerRequestId: ProviderRequestId,
  val initiatingCustomer: CustomerId,
  val sourceAccount: AccountId,
  val intent: ProviderIntent,
  val lifecycle: PaymentLifecycle,
  val version: Long,
  val providerEvidence: PaymentObservation.Snapshot?,
  val latestAmbiguity: PaymentObservation.Ambiguous?,
  val createdAt: Instant,
  val updatedAt: Instant,
)

internal fun isValidBeneficiary(value: String): Boolean = value.isNotBlank() && '\u0000' !in value
