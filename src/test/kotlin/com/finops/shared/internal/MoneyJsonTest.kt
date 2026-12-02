package com.finops.shared.internal

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.shared.MoneyValidationException
import com.finops.shared.MoneyValidationException.Reason
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MoneyJsonTest {
  private val codec = MoneyJson(jacksonObjectMapper())

  @Test
  fun `money uses a fixed scale decimal string and a currency code`() {
    assertThat(codec.encode(Money.of("125.5", Currency.EUR))).isEqualTo("""{"amount":"125.50","currency":"EUR"}""")
    assertThat(codec.encode(Money.of("20", Currency.JPY))).isEqualTo("""{"amount":"20","currency":"JPY"}""")
    assertThat(codec.encode(Money.of("-1.2", Currency.KWD))).isEqualTo("""{"amount":"-1.200","currency":"KWD"}""")
    val max = Money.ofMinorUnits(Long.MAX_VALUE, Currency.KWD)
    assertThat(codec.decode(codec.encode(max))).isEqualTo(max)
  }

  @Test
  fun `malformed or ambiguous JSON fails before monetary parsing`() {
    val invalid = listOf(
      "",
      "{",
      "null",
      "[]",
      """{"amount":125.50,"currency":"EUR"}""",
      """{"amount":"1","currency":null}""",
      """{"amount":"1"}""",
      """{"amount":"1","currency":"EUR","extra":0}""",
      """{"amount":"1","amount":"2","currency":"EUR"}""",
      """{"amount":"1","currency":"EUR"} {}""",
    )
    for (input in invalid) {
      assertThrows<IllegalArgumentException>(input) { codec.decode(input) }
    }
  }

  @Test
  fun `valid JSON shape still requires supported currency exact precision and range`() {
    assertThat(assertThrows<MoneyValidationException> { codec.decode("""{"amount":"1","currency":"USD"}""") }.reason)
      .isEqualTo(Reason.UNSUPPORTED_CURRENCY)
    assertThat(assertThrows<MoneyValidationException> { codec.decode("""{"amount":"0.1","currency":"JPY"}""") }.reason)
      .isEqualTo(Reason.INVALID_PRECISION)
    assertThrows<ArithmeticException> { codec.decode("""{"amount":"-9223372036854775808","currency":"JPY"}""") }
  }
}
