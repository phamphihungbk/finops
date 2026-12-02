package com.finops.ledger.internal

import com.finops.account.AccountId
import com.finops.ledger.LedgerAccountId
import com.finops.ledger.PostingDirection
import com.finops.shared.Currency
import java.time.Instant
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class LedgerAccountTest {
  private val id = LedgerAccountId(UUID.randomUUID())
  private val customer = AccountId(UUID.randomUUID())

  @Test
  fun `purpose determines classification normal side and code`() {
    val cash = LedgerAccount(id, LedgerAccountPurpose.SIMULATED_CASH, Currency.JPY, null, Instant.EPOCH)
    val liability = LedgerAccount(id, LedgerAccountPurpose.CUSTOMER_DEPOSIT, Currency.EUR, customer, Instant.EPOCH)
    assertThat(cash.classification).isEqualTo(LedgerAccountClassification.ASSET)
    assertThat(cash.classification.normalSide).isEqualTo(PostingDirection.DEBIT)
    assertThat(cash.code).isEqualTo("SIM_CASH_JPY")
    assertThat(liability.classification).isEqualTo(LedgerAccountClassification.LIABILITY)
    assertThat(liability.classification.normalSide).isEqualTo(PostingDirection.CREDIT)
    assertThat(liability.code).isEqualTo("CUSTOMER_DEPOSIT_${customer.value}")
  }

  @Test
  fun `system cash and customer liabilities have different ownership requirements`() {
    assertThrows<IllegalArgumentException> {
      LedgerAccount(id, LedgerAccountPurpose.SIMULATED_CASH, Currency.EUR, customer, Instant.EPOCH)
    }
    assertThrows<IllegalArgumentException> {
      LedgerAccount(id, LedgerAccountPurpose.CUSTOMER_DEPOSIT, Currency.EUR, null, Instant.EPOCH)
    }
  }
}
