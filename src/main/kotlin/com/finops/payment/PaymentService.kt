package com.finops.payment

import com.finops.account.AccountId
import com.finops.account.AccountOwnership
import com.finops.account.CustomerId
import com.finops.ledger.LedgerReservations
import com.finops.payment.internal.PostgresPaymentRepository
import com.finops.shared.Money
import com.finops.shared.RetryingTransaction
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

sealed interface PaymentCreation {
  data class Created(val payment: PaymentIntent) : PaymentCreation
  enum class Rejection : PaymentCreation { SOURCE_UNAVAILABLE, CURRENCY_MISMATCH, INVALID_AMOUNT, INVALID_BENEFICIARY }
}

@Service
class PaymentService internal constructor(
  private val ownership: AccountOwnership,
  private val payments: PostgresPaymentRepository,
  private val reservations: LedgerReservations,
  manager: PlatformTransactionManager,
) {
  private val transaction = RetryingTransaction(manager, name = "payment-reservation")

  @Transactional(propagation = Propagation.NEVER)
  fun reserve(actor: CustomerId, id: PaymentId, expectedVersion: Long) =
    transaction.execute { reservations.reserve(actor, id.value, expectedVersion) }

  @Transactional(propagation = Propagation.NEVER)
  fun cancel(actor: CustomerId, id: PaymentId, expectedVersion: Long) =
    transaction.execute { reservations.cancel(actor, id.value, expectedVersion) }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  fun create(actor: CustomerId, source: AccountId, beneficiaryReference: String, amount: Money): PaymentCreation {
    val ownedCurrency = ownership.ownedCurrency(source, actor) ?: return PaymentCreation.Rejection.SOURCE_UNAVAILABLE
    return when {
      amount.currency != ownedCurrency -> PaymentCreation.Rejection.CURRENCY_MISMATCH
      !amount.isPositive -> PaymentCreation.Rejection.INVALID_AMOUNT
      !isValidBeneficiary(beneficiaryReference) -> PaymentCreation.Rejection.INVALID_BENEFICIARY
      else -> createIntent(actor, source, ProviderIntent(beneficiaryReference, amount))
    }
  }

  private fun createIntent(actor: CustomerId, source: AccountId, intent: ProviderIntent): PaymentCreation =
    payments.create(PaymentId(UUID.randomUUID()), ProviderRequestId(UUID.randomUUID()), actor, source, intent)
      ?.let(PaymentCreation::Created) ?: PaymentCreation.Rejection.SOURCE_UNAVAILABLE
}
