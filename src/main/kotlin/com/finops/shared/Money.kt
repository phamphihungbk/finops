package com.finops.shared

import com.finops.shared.MoneyValidationException.Reason
import java.math.BigDecimal
import java.math.RoundingMode

class Money private constructor(val minorUnits: Long, val currency: Currency) {
  init {
    if (minorUnits == Long.MIN_VALUE) {
      throw ArithmeticException("Amount is outside the symmetric minor-unit range")
    }
  }

  val isZero: Boolean get() = minorUnits == 0L
  val isPositive: Boolean get() = minorUnits > 0L
  val isNegative: Boolean get() = minorUnits < 0L

  operator fun plus(other: Money): Money {
    requireSameCurrency(other)
    return ofMinorUnits(Math.addExact(minorUnits, other.minorUnits), currency)
  }

  operator fun minus(other: Money): Money {
    requireSameCurrency(other)
    return ofMinorUnits(Math.subtractExact(minorUnits, other.minorUnits), currency)
  }

  operator fun unaryMinus(): Money = ofMinorUnits(Math.negateExact(minorUnits), currency)

  operator fun compareTo(other: Money): Int {
    requireSameCurrency(other)
    return minorUnits.compareTo(other.minorUnits)
  }

  fun abs(): Money = if (isNegative) -this else this

  fun decimalAmount(): String = BigDecimal.valueOf(minorUnits, currency.decimalPlaces).toPlainString()

  override fun equals(other: Any?): Boolean =
    other is Money && minorUnits == other.minorUnits && currency == other.currency

  override fun hashCode(): Int = 31 * minorUnits.hashCode() + currency.hashCode()

  private fun requireSameCurrency(other: Money) {
    if (currency != other.currency) throw MoneyValidationException(Reason.CURRENCY_MISMATCH)
  }

  companion object {
    private val decimalPattern = Regex("-?[0-9]+(?:\\.[0-9]+)?")

    fun of(amount: String, currency: Currency): Money {
      if (!decimalPattern.matches(amount)) throw MoneyValidationException(Reason.INVALID_AMOUNT)
      val decimal = BigDecimal(amount)
      val scaled = try {
        decimal.setScale(currency.decimalPlaces, RoundingMode.UNNECESSARY)
      } catch (failure: ArithmeticException) {
        throw MoneyValidationException(Reason.INVALID_PRECISION, failure)
      }
      return ofMinorUnits(scaled.unscaledValue().longValueExact(), currency)
    }

    fun ofMinorUnits(minorUnits: Long, currency: Currency): Money = Money(minorUnits, currency)

    fun zero(currency: Currency): Money = ofMinorUnits(0L, currency)
  }
}
