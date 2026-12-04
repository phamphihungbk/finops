package com.finops

import com.finops.account.AccountEligibility
import com.finops.account.AccountOwnership
import com.finops.account.internal.AccountController
import com.finops.account.internal.PostgresAccountRepository
import com.finops.ledger.LedgerReservations
import com.finops.ledger.LedgerService
import com.finops.ledger.LedgerTransfers
import com.finops.ledger.internal.AccountBalanceController
import com.finops.ledger.internal.LedgerBalanceQuery
import com.finops.ledger.internal.PostgresLedgerRepository
import com.finops.notification.NotificationReplay
import com.finops.notification.internal.NotificationStore
import com.finops.outbox.OutboxAppender
import com.finops.outbox.internal.OutboxWorker
import com.finops.payment.PaymentService
import com.finops.payment.internal.PaymentTransitions
import com.finops.payment.internal.SimulatedPaymentProvider
import com.finops.reconciliation.internal.ReconciliationStore
import com.finops.risk.RiskAdmission
import com.finops.risk.internal.RiskSimulator
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.shared.internal.MoneyJson
import com.finops.transfer.TransferService
import com.finops.transfer.internal.PostgresTransferRepository
import com.finops.transfer.internal.TransferController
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
    assertThat(ledger.isExposed(LedgerTransfers::class.java)).isTrue()
    assertThat(ledger.isExposed(LedgerReservations::class.java)).isTrue()
    modules.verify()
  }

  @Test
  fun `transfer uses public account ledger shared risk and outbox APIs`() {
    val modules = ApplicationModules.of(FinOpsApplication::class.java)
    val transfer = modules.getModuleByName("transfer").orElseThrow()
    assertThat(transfer.isExposed(TransferService::class.java)).isTrue()
    assertThat(transfer.isExposed(PostgresTransferRepository::class.java)).isFalse()
    assertThat(transfer.isExposed(TransferController::class.java)).isFalse()
    assertThat(transfer.getDirectDependencies(modules).stream().map { it.targetModule.identifier.toString() }.toList())
      .containsOnly("account", "ledger", "outbox", "risk", "shared")
    val outbox = modules.getModuleByName("outbox").orElseThrow()
    assertThat(outbox.isExposed(OutboxAppender::class.java)).isTrue()
    assertThat(outbox.isExposed(OutboxWorker::class.java)).isFalse()
    assertThat(outbox.getDirectDependencies(modules).stream().map { it.targetModule.identifier.toString() }.toList())
      .containsOnly("eventdelivery")
    val completion = modules.getModuleByName("transfercompletion").orElseThrow()
    assertThat(
      completion.getDirectDependencies(modules).stream().map {
        it.targetModule.identifier.toString()
      }.toList(),
    )
      .containsOnly("eventdelivery")
    modules.verify()
  }

  @Test
  fun `Notifications owns its private store and depends only on event delivery`() {
    val modules = ApplicationModules.of(FinOpsApplication::class.java)
    val notification = modules.getModuleByName("notification").orElseThrow()
    assertThat(notification.isExposed(NotificationReplay::class.java)).isTrue()
    assertThat(notification.isExposed(NotificationStore::class.java)).isFalse()
    assertThat(
      notification.getDirectDependencies(modules).stream().map {
        it.targetModule.identifier.toString()
      }.toList(),
    )
      .containsOnly("eventdelivery")
    modules.verify()
  }

  @Test
  fun `payment uses public account ledger risk and shared APIs without delivery dependencies`() {
    val modules = ApplicationModules.of(FinOpsApplication::class.java)
    val payment = modules.getModuleByName("payment").orElseThrow()
    assertThat(payment.isExposed(PaymentService::class.java)).isTrue()
    assertThat(payment.isExposed(PaymentTransitions::class.java)).isFalse()
    assertThat(payment.isExposed(SimulatedPaymentProvider::class.java)).isFalse()
    assertThat(payment.getDirectDependencies(modules).stream().map { it.targetModule.identifier.toString() }.toList())
      .containsOnly("account", "ledger", "risk", "shared")
    modules.verify()
  }

  @Test
  fun `risk exposes admission and isolates its simulator implementation`() {
    val modules = ApplicationModules.of(FinOpsApplication::class.java)
    val risk = modules.getModuleByName("risk").orElseThrow()
    assertThat(risk.isExposed(RiskAdmission::class.java)).isTrue()
    assertThat(risk.isExposed(RiskSimulator::class.java)).isFalse()
    assertThat(risk.getDirectDependencies(modules).stream().map { it.targetModule.identifier.toString() }.toList())
      .containsOnly("shared")
    modules.verify()
  }

  @Test
  fun `reconciliation owns private capture storage and depends on payment and shared`() {
    val modules = ApplicationModules.of(FinOpsApplication::class.java)
    val reconciliation = modules.getModuleByName("reconciliation").orElseThrow()
    assertThat(reconciliation.isExposed(ReconciliationStore::class.java)).isFalse()
    val dependencies = reconciliation.getDirectDependencies(modules).stream()
      .map { it.targetModule.identifier.toString() }.toList()
    assertThat(dependencies).containsOnly("payment", "shared")
    modules.verify()
  }
}
