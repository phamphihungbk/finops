package com.finops.account.internal

import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.shared.Currency
import java.time.Instant

internal enum class AccountStatus {
  PENDING,
  ACTIVE,
  BLOCKED,
  CLOSED,
}

internal enum class AccountAction(val from: AccountStatus, val to: AccountStatus) {
  ACTIVATE(AccountStatus.PENDING, AccountStatus.ACTIVE),
  BLOCK(AccountStatus.ACTIVE, AccountStatus.BLOCKED),
  UNBLOCK(AccountStatus.BLOCKED, AccountStatus.ACTIVE),
}

internal class Account private constructor(
  val id: AccountId,
  val customerId: CustomerId,
  val currency: Currency,
  val status: AccountStatus,
  val createdAt: Instant,
  val updatedAt: Instant,
) {
  init {
    require(currency == Currency.EUR) { "Customer accounts require EUR" }
    require(updatedAt >= createdAt) { "Account modification time precedes creation" }
  }

  val isEligible: Boolean
    get() = status == AccountStatus.ACTIVE

  fun transition(action: AccountAction, now: Instant): Account? = if (status == action.from) {
    Account(id, customerId, currency, action.to, createdAt, maxOf(now, updatedAt))
  } else {
    null
  }

  companion object {
    fun open(id: AccountId, customerId: CustomerId, currency: Currency, now: Instant): Account =
      Account(id, customerId, currency, AccountStatus.PENDING, now, now)

    // Keep every persisted field explicit at the domain boundary.
    @Suppress("LongParameterList")
    fun restore(
      id: AccountId,
      customerId: CustomerId,
      currency: Currency,
      status: AccountStatus,
      createdAt: Instant,
      updatedAt: Instant,
    ): Account = Account(id, customerId, currency, status, createdAt, updatedAt)
  }
}
