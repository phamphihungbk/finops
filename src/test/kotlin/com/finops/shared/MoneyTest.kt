package com.finops.shared

import com.finops.shared.MoneyValidationException.Reason
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MoneyTest {
  @Test
  fun `currency codes identify supported denominations and their scales`() {
    assertThat(Currency.entries.associate { it.code to it.decimalPlaces })
      .containsExactlyEntriesOf(mapOf("EUR" to 2, "JPY" to 0, "KWD" to 3))
    assertThat(Currency.fromCode("KWD")).isEqualTo(Currency.KWD)
    assertThat(assertThrows<MoneyValidationException> { Currency.fromCode("eur") }.reason)
      .isEqualTo(Reason.INVALID_CURRENCY_CODE)
    assertThat(assertThrows<MoneyValidationException> { Currency.fromCode("USD") }.reason)
      .isEqualTo(Reason.UNSUPPORTED_CURRENCY)
  }

  @Test
  fun `parsing preserves each currency scale and removes only redundant zeros`() {
    assertThat(Money.of("10.000", Currency.EUR).decimalAmount()).isEqualTo("10.00")
    assertThat(Money.of("12.000", Currency.JPY).decimalAmount()).isEqualTo("12")
    assertThat(Money.of("-1.001", Currency.KWD).minorUnits).isEqualTo(-1001L)
    assertThat(Money.of("-0.000", Currency.EUR)).isEqualTo(Money.zero(Currency.EUR))
    assertThat(Money.zero(Currency.KWD).decimalAmount()).isEqualTo("0.000")
  }

  @Test
  fun `invalid syntax and fractional minor units fail with different reasons`() {
    for (input in listOf("", " 1", "1 ", "1e2", "1,23", "NaN", "+2", ".2", "2.", "１２")) {
      assertThat(assertThrows<MoneyValidationException> { Money.of(input, Currency.EUR) }.reason)
        .describedAs(input).isEqualTo(Reason.INVALID_AMOUNT)
    }
    for ((currency, amount) in mapOf(Currency.EUR to "10.001", Currency.JPY to "1.1", Currency.KWD to "-1.0001")) {
      assertThat(assertThrows<MoneyValidationException> { Money.of(amount, currency) }.reason)
        .isEqualTo(Reason.INVALID_PRECISION)
    }
  }

  @Test
  fun `decimal and minor unit construction agree at both bounds for every currency`() {
    val maxima = mapOf(
      Currency.EUR to "92233720368547758.07",
      Currency.JPY to "9223372036854775807",
      Currency.KWD to "9223372036854775.807",
    )
    for ((currency, maximum) in maxima) {
      val max = Money.of(maximum, currency)
      val min = Money.of("-$maximum", currency)
      assertThat(max.minorUnits).isEqualTo(Long.MAX_VALUE)
      assertThat(min.minorUnits).isEqualTo(-Long.MAX_VALUE)
      assertThat(-max).isEqualTo(min)
      assertThat(min.abs()).isEqualTo(max)
      assertThrows<ArithmeticException> { Money.ofMinorUnits(Long.MIN_VALUE, currency) }
    }
    assertThrows<ArithmeticException> { Money.of("92233720368547758.08", Currency.EUR) }
    assertThrows<ArithmeticException> { Money.of("-92233720368547758.08", Currency.EUR) }
    assertThrows<ArithmeticException> { Money.of("-9223372036854775809", Currency.JPY) }
  }

  @Test
  fun `same currency operations preserve precision and leave inputs unchanged`() {
    val left = Money.of("100.01", Currency.EUR)
    val right = Money.of("25.50", Currency.EUR)
    assertThat((left + right).decimalAmount()).isEqualTo("125.51")
    assertThat((left - right).decimalAmount()).isEqualTo("74.51")
    assertThat(left > right).isTrue()
    assertThat(left.isPositive).isTrue()
    assertThat((-right).isNegative).isTrue()
    assertThat((left - left).isZero).isTrue()
    assertThat((-right).abs()).isEqualTo(right)
    assertThat(left.decimalAmount()).isEqualTo("100.01")
    assertThat(right.decimalAmount()).isEqualTo("25.50")
  }

  @Test
  fun `addition and subtraction reject overflow and the reserved long minimum`() {
    val max = Money.ofMinorUnits(Long.MAX_VALUE, Currency.EUR)
    val min = -max
    val unit = Money.ofMinorUnits(1, Currency.EUR)
    assertThrows<ArithmeticException> { max + unit }
    assertThrows<ArithmeticException> { max - -unit }
    assertThrows<ArithmeticException> { min - unit }
    assertThrows<ArithmeticException> { min + -unit }
    assertThrows<ArithmeticException> { min - max }
  }

  @Test
  fun `amounts from different currencies cannot be added subtracted or ordered`() {
    val euro = Money.of("1", Currency.EUR)
    val yen = Money.of("1", Currency.JPY)
    val failures = listOf(
      assertThrows<MoneyValidationException> { euro + yen },
      assertThrows<MoneyValidationException> { euro - yen },
      assertThrows<MoneyValidationException> { euro.compareTo(yen) },
    )
    assertThat(failures.map { it.reason }).containsOnly(Reason.CURRENCY_MISMATCH)
  }

  @Test
  fun `equal decimal aliases deduplicate in sets and retrieve identical map keys`() {
    val euro = Money.of("10", Currency.EUR)
    val scaled = Money.of("10.0", Currency.EUR)
    val canonical = Money.of("10.00", Currency.EUR)
    val yen = Money.ofMinorUnits(euro.minorUnits, Currency.JPY)
    assertThat(euro == canonical).isTrue()
    assertThat(euro.hashCode()).isEqualTo(canonical.hashCode())
    assertThat(euro.compareTo(canonical)).isZero()
    assertThat(hashSetOf(euro, scaled, canonical, yen)).containsExactlyInAnyOrder(euro, yen)
    assertThat(hashMapOf(euro to "euro", yen to "yen")[canonical]).isEqualTo("euro")
  }
}
