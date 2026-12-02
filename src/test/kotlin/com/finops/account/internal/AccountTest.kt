package com.finops.account.internal

import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.shared.Currency
import java.time.Instant
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test

class AccountTest {
  private val id = AccountId(UUID.randomUUID())
  private val customer = CustomerId(UUID.randomUUID())
  private val createdAt = Instant.parse("2026-01-01T10:00:00Z")

  @Test
  fun `new accounts retain owner and EUR currency and start pending`() {
    val account = Account.open(id, customer, Currency.EUR, createdAt)

    assertThat(account.id).isEqualTo(id)
    assertThat(account.customerId).isEqualTo(customer)
    assertThat(account.currency).isEqualTo(Currency.EUR)
    assertThat(account.status).isEqualTo(AccountStatus.PENDING)
    assertThat(account.createdAt).isEqualTo(createdAt)
    assertThat(account.updatedAt).isEqualTo(createdAt)
    assertThat(account.isEligible).isFalse()
  }

  @Test
  fun `money denominations outside EUR cannot open customer accounts`() {
    for (currency in listOf(Currency.JPY, Currency.KWD)) {
      assertThatIllegalArgumentException().isThrownBy { Account.open(id, customer, currency, createdAt) }
    }
  }

  @Test
  fun `each state accepts only its documented action and closed is terminal`() {
    val allowed = mapOf(
      (AccountStatus.PENDING to AccountAction.ACTIVATE) to AccountStatus.ACTIVE,
      (AccountStatus.ACTIVE to AccountAction.BLOCK) to AccountStatus.BLOCKED,
      (AccountStatus.BLOCKED to AccountAction.UNBLOCK) to AccountStatus.ACTIVE,
    )
    for (status in AccountStatus.entries) {
      val account = Account.restore(id, customer, Currency.EUR, status, createdAt, createdAt)
      for (action in AccountAction.entries) {
        val updated = account.transition(action, createdAt.plusSeconds(1))
        assertThat(updated?.status).describedAs("$status with $action").isEqualTo(allowed[status to action])
      }
      assertThat(account.isEligible).isEqualTo(status == AccountStatus.ACTIVE)
      assertThat(account.status).isEqualTo(status)
    }
  }

  @Test
  fun `modification time cannot precede creation or move backwards`() {
    assertThatIllegalArgumentException().isThrownBy {
      Account.restore(id, customer, Currency.EUR, AccountStatus.PENDING, createdAt, createdAt.minusSeconds(1))
    }

    val pending = Account.open(id, customer, Currency.EUR, createdAt)
    val activated = requireNotNull(pending.transition(AccountAction.ACTIVATE, createdAt.minusSeconds(1)))
    assertThat(activated.updatedAt).isEqualTo(createdAt)
    assertThat(pending.status).isEqualTo(AccountStatus.PENDING)
  }
}
