package com.finops.account.internal

import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.shared.Currency
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

internal sealed interface AccountTransitionResult {
  data class Updated(val account: Account) : AccountTransitionResult
  data object NotFound : AccountTransitionResult
  data object InvalidTransition : AccountTransitionResult
}

@Service
internal class AccountService(private val accounts: PostgresAccountRepository) {
  @Transactional
  fun open(owner: CustomerId, currency: Currency): Account {
    val account = Account.open(AccountId(UUID.randomUUID()), owner, currency, now())
    accounts.insert(account)
    return account
  }

  fun findOwned(id: AccountId, owner: CustomerId): Account? = accounts.findOwned(id, owner)

  fun listOwned(owner: CustomerId, offset: Int, limit: Int): List<Account> = accounts.listOwned(owner, offset, limit)

  @Transactional(isolation = Isolation.READ_COMMITTED)
  fun transition(id: AccountId, action: AccountAction): AccountTransitionResult {
    val current = accounts.lock(id) ?: return AccountTransitionResult.NotFound
    val updated = current.transition(action, now())
    return if (updated == null) {
      AccountTransitionResult.InvalidTransition
    } else {
      accounts.updateState(updated)
      AccountTransitionResult.Updated(updated)
    }
  }

  private fun now(): Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)
}
