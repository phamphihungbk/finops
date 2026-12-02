package com.finops.shared

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.finops.shared.internal.MoneyJson
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class MoneyPropertyTest {
  @Test
  fun `checked arithmetic satisfies exact additive laws within safe bounds`() = runBlocking {
    val bound = Long.MAX_VALUE / 3
    val amounts = Arb.long(-bound, bound)
    for (currency in Currency.entries) {
      checkAll(amounts, amounts, amounts) { first, second, third ->
        val a = Money.ofMinorUnits(first, currency)
        val b = Money.ofMinorUnits(second, currency)
        val c = Money.ofMinorUnits(third, currency)
        val zero = Money.zero(currency)

        assertThat(a + zero).isEqualTo(a)
        assertThat(a + -a).isEqualTo(zero)
        assertThat(a + b).isEqualTo(b + a)
        assertThat((a + b) + c).isEqualTo(a + (b + c))
        assertThat((a + b) - b).isEqualTo(a)
        assertThat((a + b).currency).isEqualTo(currency)
        assertThat((a + b).minorUnits).isEqualTo(first + second)
        assertThat(a.compareTo(b)).isEqualTo(first.compareTo(second))
      }
    }
  }

  @Test
  fun `decimal and JSON round trips preserve equality hashing and ordering across the range`() = runBlocking {
    val codec = MoneyJson(jacksonObjectMapper())
    val amounts = Arb.long(-Long.MAX_VALUE, Long.MAX_VALUE)
    for (currency in Currency.entries) {
      checkAll(amounts) { amount ->
        val original = Money.ofMinorUnits(amount, currency)
        val parsed = Money.of(original.decimalAmount(), currency)
        assertThat(parsed).isEqualTo(original)
        assertThat(parsed.hashCode()).isEqualTo(original.hashCode())
        assertThat(parsed.compareTo(original)).isZero()
        assertThat(codec.decode(codec.encode(original))).isEqualTo(original)
      }
    }
  }
}
