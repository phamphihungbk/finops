package com.finops.shared

@Suppress("MagicNumber") // Each literal is the ISO 4217 minor-unit scale for its currency.
enum class Currency(val decimalPlaces: Int) {
  EUR(2),
  JPY(0),
  KWD(3),
  ;

  val code: String
    get() = name

  companion object {
    private val codePattern = Regex("[A-Z]{3}")

    fun fromCode(code: String): Currency {
      if (!codePattern.matches(code)) {
        throw MoneyValidationException(MoneyValidationException.Reason.INVALID_CURRENCY_CODE)
      }
      return entries.firstOrNull { it.code == code }
        ?: throw MoneyValidationException(MoneyValidationException.Reason.UNSUPPORTED_CURRENCY)
    }
  }
}
