package com.finops.account

import com.finops.account.internal.PostgresAccountRepository
import com.finops.shared.Currency
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

@Service
class AccountEligibility internal constructor(private val accounts: PostgresAccountRepository) {
  /** Returns a point-in-time status check. Financial writes must recheck under their transaction's locking protocol. */
  fun isEligible(accountId: AccountId): Boolean = accounts.find(accountId)?.isEligible == true

  /** Locks the account on the caller's transaction until that transaction completes. */
  @Transactional(propagation = Propagation.MANDATORY)
  fun lockEligibility(accountId: AccountId): LockedAccountEligibility {
    val account = accounts.lock(accountId) ?: return LockedAccountEligibility.Missing
    return if (account.isEligible) {
      LockedAccountEligibility.Active(
        account.currency,
      )
    } else {
      LockedAccountEligibility.Inactive
    }
  }
}

sealed interface LockedAccountEligibility {
  data class Active(val currency: Currency) : LockedAccountEligibility
  data object Missing : LockedAccountEligibility
  data object Inactive : LockedAccountEligibility
}
