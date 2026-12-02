package com.finops.account

import com.finops.account.internal.PostgresAccountRepository
import org.springframework.stereotype.Service

@Service
class AccountEligibility internal constructor(private val accounts: PostgresAccountRepository) {
  /** Returns a point-in-time status check. Financial writes must recheck under their transaction's locking protocol. */
  fun isEligible(accountId: AccountId): Boolean = accounts.find(accountId)?.isEligible == true
}
