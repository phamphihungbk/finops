package com.finops

import com.finops.account.AccountEligibility
import com.finops.account.internal.AccountController
import com.finops.account.internal.PostgresAccountRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.modulith.core.ApplicationModules

class ArchitectureTest {
  @Test
  fun `account module is detected and application module boundaries are valid`() {
    val modules = ApplicationModules.of(FinOpsApplication::class.java)
    val account = modules.getModuleByName("account").orElseThrow()
    assertThat(account.isExposed(AccountEligibility::class.java)).isTrue()
    assertThat(account.isExposed(AccountController::class.java)).isFalse()
    assertThat(account.isExposed(PostgresAccountRepository::class.java)).isFalse()
    modules.verify()
  }
}
