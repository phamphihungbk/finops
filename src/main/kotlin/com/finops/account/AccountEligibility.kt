package com.finops.account

import com.finops.account.internal.PostgresAccountRepository
import com.finops.shared.Currency
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

@Service
class AccountEligibility internal constructor(
  private val accounts: PostgresAccountRepository,
  private val ownership: AccountOwnership,
) {
  fun ownedCurrency(accountId: AccountId, customerId: CustomerId): Currency? =
    ownership.ownedCurrency(accountId, customerId)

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

  @Transactional(propagation = Propagation.MANDATORY)
  fun lockTransferAccounts(source: AccountId, destination: AccountId): Map<AccountId, LockedTransferAccount> =
    accounts.lockPair(source, destination).associate {
      it.id to LockedTransferAccount(it.customerId, it.currency, it.isEligible)
    }
}

sealed interface LockedAccountEligibility {
  data class Active(val currency: Currency) : LockedAccountEligibility
  data object Missing : LockedAccountEligibility
  data object Inactive : LockedAccountEligibility
}

data class LockedTransferAccount(val owner: CustomerId, val currency: Currency, val active: Boolean)
