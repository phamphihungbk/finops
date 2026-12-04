package com.finops.payment.internal

import com.finops.payment.PaymentId
import com.finops.payment.PaymentObservation
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

internal sealed interface PaymentTransition {
  data object Recorded : PaymentTransition
  data object AlreadyRecorded : PaymentTransition
  enum class Rejection : PaymentTransition {
    NOT_FOUND,
    ILLEGAL_TRANSITION,
    INVALID_INPUT,
    INTENT_MISMATCH,
    STALE_EVIDENCE,
    STALE_OBSERVATION,
    EVIDENCE_CONFLICT,
    VERSION_CONFLICT,
  }
}

@Service
internal class PaymentTransitions(private val payments: PostgresPaymentRepository) {
  @Transactional(isolation = Isolation.READ_COMMITTED)
  fun record(id: PaymentId, expectedVersion: Long, observation: PaymentObservation): PaymentTransition =
    when (val result = payments.record(id, expectedVersion, observation)) {
      "RECORDED" -> PaymentTransition.Recorded
      "ALREADY_RECORDED" -> PaymentTransition.AlreadyRecorded
      else -> PaymentTransition.Rejection.valueOf(result)
    }
}
