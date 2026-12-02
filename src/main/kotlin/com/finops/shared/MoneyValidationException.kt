package com.finops.shared

class MoneyValidationException(val reason: Reason, cause: Throwable? = null) :
  IllegalArgumentException(
    reason.message,
    cause,
  ) {
  enum class Reason(val message: String) {
    INVALID_AMOUNT("Expected a plain decimal amount"),
    INVALID_CURRENCY_CODE("Expected a three-letter uppercase currency code"),
    UNSUPPORTED_CURRENCY("Currency is unsupported"),
    INVALID_PRECISION("Amount contains fractional minor units"),
    CURRENCY_MISMATCH("Amounts must have the same currency"),
  }
}
