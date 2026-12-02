package com.finops.account

import com.finops.account.internal.PostgresAccountRepository
import com.finops.shared.Currency
import org.springframework.stereotype.Service

@Service
class AccountOwnership internal constructor(private val accounts: PostgresAccountRepository) {
  fun ownedCurrency(accountId: AccountId, customerId: CustomerId): Currency? =
    accounts.findOwned(accountId, customerId)?.currency
}
