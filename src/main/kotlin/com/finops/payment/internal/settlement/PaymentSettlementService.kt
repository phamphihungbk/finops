package com.finops.payment.internal.settlement

import com.finops.ledger.LedgerPaymentEffects
import com.finops.ledger.PaymentEffect
import com.finops.payment.PaymentId
import com.finops.payment.ProviderRequestId
import com.finops.shared.RetryingTransaction
import com.finops.shared.sqlState
import java.util.UUID
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

@Service
internal class PaymentSettlementService(
  private val ledger: LedgerPaymentEffects,
  manager: PlatformTransactionManager,
  @Value("\${finops.payment.settlement.enabled:false}") private val enabled: Boolean,
) {
  private val outcomes = RetryingTransaction(manager, name = "payment-outcome-apply")
  private val reversals = RetryingTransaction(manager, name = "payment-reversal-apply")

  @Transactional(propagation = Propagation.NEVER)
  fun apply(id: PaymentId, request: ProviderRequestId, revision: Long, version: Long): PaymentEffect = if (enabled) {
    outcomes.execute { ledger.applyOutcome(id.value, request.value, revision, version) }
  } else {
    PaymentEffect.Rejection.DISABLED
  }

  @Transactional(propagation = Propagation.NEVER)
  fun reverse(id: PaymentId, reversal: UUID, version: Long): PaymentEffect {
    if (!enabled) return PaymentEffect.Rejection.DISABLED
    return try {
      reversals.execute { ledger.applyReversal(id.value, reversal, version) }
    } catch (failure: DataAccessException) {
      if (failure.sqlState() != "22003") throw failure
      PaymentEffect.Rejection.BALANCE_RANGE
    }
  }
}
