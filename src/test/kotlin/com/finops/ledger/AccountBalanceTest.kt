package com.finops.ledger

import com.finops.account.AccountId
import com.finops.shared.Currency
import com.finops.shared.Money
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class AccountBalanceTest {
  private val id = AccountId(UUID.randomUUID())

  @Test
  fun `available is derived from booked and preserves currency while holds are absent`() {
    for (currency in Currency.entries) {
      val booked = Money.ofMinorUnits(115, currency)
      val balance = AccountBalance(id, booked)
      assertThat(balance.accountId).isEqualTo(id)
      assertThat(balance.available).isEqualTo(booked)
      assertThat(balance.available.currency).isEqualTo(currency)
      assertThat(AccountBalance(id, Money.zero(currency)).available.isZero).isTrue()
    }
  }

  @Test
  fun `customer representation rejects a negative booked balance`() {
    assertThrows<IllegalArgumentException> { AccountBalance(id, Money.of("-0.01", Currency.EUR)) }
  }
}
