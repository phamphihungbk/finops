package com.finops

import com.finops.account.AccountEligibility
import com.finops.account.AccountOwnership
import com.finops.account.internal.AccountController
import com.finops.account.internal.PostgresAccountRepository
import com.finops.ledger.LedgerService
import com.finops.ledger.internal.AccountBalanceController
import com.finops.ledger.internal.LedgerBalanceQuery
import com.finops.ledger.internal.PostgresLedgerRepository
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.shared.internal.MoneyJson
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.modulith.core.ApplicationModules

class ArchitectureTest {
  @Test
  fun `account shared and ledger modules expose only their intended APIs`() {
    val modules = ApplicationModules.of(FinOpsApplication::class.java)
    val account = modules.getModuleByName("account").orElseThrow()
    assertThat(account.isExposed(AccountEligibility::class.java)).isTrue()
    assertThat(account.isExposed(AccountOwnership::class.java)).isTrue()
    assertThat(account.isExposed(AccountController::class.java)).isFalse()
    assertThat(account.isExposed(PostgresAccountRepository::class.java)).isFalse()
    val shared = modules.getModuleByName("shared").orElseThrow()
    assertThat(shared.isExposed(Currency::class.java)).isTrue()
    assertThat(shared.isExposed(Money::class.java)).isTrue()
    assertThat(shared.isExposed(MoneyJson::class.java)).isFalse()
    val ledger = modules.getModuleByName("ledger").orElseThrow()
    assertThat(ledger.isExposed(LedgerService::class.java)).isTrue()
    assertThat(ledger.isExposed(PostgresLedgerRepository::class.java)).isFalse()
    assertThat(ledger.isExposed(LedgerBalanceQuery::class.java)).isFalse()
    assertThat(ledger.isExposed(AccountBalanceController::class.java)).isFalse()
    assertThat(ledger.getDirectDependencies(modules).stream().map { it.targetModule.identifier.toString() }.toList())
      .containsOnly("account", "shared")
    modules.verify()
  }
}
