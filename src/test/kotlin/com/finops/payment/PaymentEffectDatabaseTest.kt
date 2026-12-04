package com.finops.payment

import com.finops.ledger.PaymentEffect
import com.finops.payment.internal.settlement.PaymentSettlementService
import com.finops.shared.sqlState
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping

internal class PaymentEffectDatabaseTest : SettlementFixture() {
  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  private lateinit var routes: RequestMappingHandlerMapping

  @Test
  fun `PS-01 PS-29 execute grants authorize guarded operations without authorizing direct writes`() {
    val payment = observed(ProviderOutcome.SUCCEEDED)
    val role = "phase54_runtime_test"
    jdbc.execute("create role $role")
    installGrant(role, "grant-ledger-runtime.sql")
    installGrant(role, "grant-payment-runtime.sql")
    assertThat(rejected(role) { rawApply(payment) }?.sqlState()).isEqualTo("42501")
    installGrant(role, "grant-payment-settlement-runtime.sql")
    tx.executeWithoutResult {
      jdbc.execute("set local role $role")
      rawApply(payment)
    }
    assertThat(reload(payment).lifecycle).isEqualTo(PaymentLifecycle.SETTLED)
    for (table in listOf(
      "payment",
      "ledger_hold",
      "payment_application",
      "payment_reversal_confirmation",
      "payment_reversal",
    )) {
      assertThat(rejected(role) { jdbc.execute("delete from finops.$table") }?.sqlState()).isEqualTo("42501")
    }
    assertThat(routes.handlerMethods.values).noneMatch { it.beanType.packageName.startsWith("com.finops.payment") }
  }

  @Test
  fun `PS-26 deferred SQL guards reject wrong financial records and preserve holds and history`() {
    val payment = observed(ProviderOutcome.SUCCEEDED)
    val before = financial.capture()
    val original = row(payment.id)
    for (stage in listOf<(PaymentIntent) -> Unit>(
      { jdbc.update("update finops.payment set lifecycle = 'SETTLED' where id = ?", it.id.value) },
      { fakeRejection(it) },
      { fakeSettlementWithWrongCredit(it) },
    )) {
      assertThat(rejected { stage(payment) }?.sqlState()).isEqualTo("23514")
      assertThat(financial.capture()).isEqualTo(before)
      assertThat(row(payment.id)).isEqualTo(original)
      assertThat(hold(payment.id)).containsEntry("status", "ACTIVE")
    }
  }

  @Test
  fun `PS-27 reversal rows and inverse journal require original postings and matching confirmation`() {
    val payment = settled()
    val verified = storedConfirmation(payment)
    val before = financial.capture()
    assertThat(
      rejected {
        jdbc.update("update finops.payment set lifecycle = 'REVERSED' where id = ?", payment.id.value)
      }?.sqlState(),
    ).isEqualTo("23514")
    assertThat(
      rejected {
        val badJournal =
          stageJournal(
            "PAYMENT_REVERSAL",
            verified.reversalId,
            SIMULATION_CASH_ID,
            liability(payment.sourceAccount),
            7999,
          )
        jdbc.update(
          "insert into finops.payment_reversal values (?, ?, ?)",
          payment.id.value,
          verified.reversalId,
          badJournal,
        )
        jdbc.update("update finops.payment set lifecycle = 'REVERSED' where id = ?", payment.id.value)
      }?.sqlState(),
    ).isEqualTo("23514")
    assertThat(reload(payment)).isEqualTo(payment)
    assertThat(financial.capture()).isEqualTo(before)
  }

  @Test
  fun `PS-28 even balanced sealed payment journals cannot commit without matching financial records`() {
    val payment = settled()
    val liability = liability(payment.sourceAccount)
    val before = financial.capture()
    val role = "phase54_raw_journal_test"
    jdbc.execute("create role $role")
    installGrant(role, "grant-ledger-runtime.sql")
    for ((source, debit, credit) in listOf(
      Triple("PAYMENT_SETTLEMENT", liability, SIMULATION_CASH_ID),
      Triple("PAYMENT_REVERSAL", SIMULATION_CASH_ID, liability),
    )) {
      val failure = rejected(role) { stageJournal(source, UUID.randomUUID(), debit, credit, 1000) }
      assertThat(failure?.sqlState()).isEqualTo("23514")
      assertThat(failure).hasStackTraceContaining("matching financial record")
      assertThat(financial.capture()).isEqualTo(before)
    }
  }

  @Test
  fun `PS-33 disabled outcome and reversal execution leave all financial effects untouched`() {
    val service = PaymentSettlementService(ledgerEffects, manager, enabled = false)
    val observed = observed(ProviderOutcome.SUCCEEDED)
    val paid = settled()
    val verified = storedConfirmation(paid)
    val before = financial.capture()
    assertThat(
      service.apply(observed.id, observed.providerRequestId, 1, observed.version),
    ).isEqualTo(PaymentEffect.Rejection.DISABLED)
    assertThat(service.reverse(paid.id, verified.reversalId, paid.version)).isEqualTo(PaymentEffect.Rejection.DISABLED)
    assertThat(financial.capture()).isEqualTo(before)
    assertThat(reload(observed)).isEqualTo(observed)
    assertThat(reload(paid)).isEqualTo(paid)
  }

  private fun rawApply(payment: PaymentIntent) = jdbc.queryForMap(
    "select * from finops.apply_payment_outcome(?, ?, 1, ?)",
    payment.id.value,
    payment.providerRequestId.value,
    payment.version,
  )

  private fun fakeRejection(payment: PaymentIntent) {
    jdbc.update("update finops.payment set lifecycle = 'REJECTED' where id = ?", payment.id.value)
    jdbc.update("update finops.ledger_hold set status = 'RELEASED' where payment_id = ?", payment.id.value)
    jdbc.update(
      "insert into finops.payment_application values (?, ?, 1, 'REJECTED', null)",
      payment.id.value,
      payment.providerRequestId.value,
    )
  }

  private fun fakeSettlementWithWrongCredit(payment: PaymentIntent) {
    val other = funded(10)
    val id = UUID.randomUUID()
    jdbc.update(
      "insert into finops.journal_entry values (?, 'PAYMENT_SETTLEMENT', ?, 'EUR', now(), now(), false)",
      id,
      payment.id.value,
    )
    jdbc.update(
      "update finops.ledger_hold set status = 'CONSUMED', consumption_journal_id = ? where payment_id = ?",
      id,
      payment.id.value,
    )
    seal(id, liability(payment.sourceAccount), liability(other), 8000)
    jdbc.update(
      "insert into finops.payment_application values (?, ?, 1, 'SUCCEEDED', ?)",
      payment.id.value,
      payment.providerRequestId.value,
      id,
    )
    jdbc.update("update finops.payment set lifecycle = 'SETTLED' where id = ?", payment.id.value)
  }

  private fun stageJournal(source: String, reference: UUID, debit: UUID, credit: UUID, amount: Long): UUID {
    val id = UUID.randomUUID()
    jdbc.update("insert into finops.journal_entry values (?, ?, ?, 'EUR', now(), now(), false)", id, source, reference)
    seal(id, debit, credit, amount)
    return id
  }

  private fun seal(id: UUID, debit: UUID, credit: UUID, amount: Long) {
    jdbc.update(
      "insert into finops.ledger_posting values (?, 1, ?, 'EUR', 'DEBIT', ?), (?, 2, ?, 'EUR', 'CREDIT', ?)",
      id,
      debit,
      amount,
      id,
      credit,
      amount,
    )
    jdbc.update("update finops.journal_entry set sealed = true where id = ?", id)
  }

  private fun rejected(role: String? = null, action: () -> Unit): Throwable? = catchThrowable {
    tx.executeWithoutResult {
      if (role != null) jdbc.execute("set local role $role")
      action()
    }
  }

  private fun installGrant(role: String, name: String) {
    val script = Files.readString(Path.of("scripts", name)).lineSequence().filterNot { it.startsWith("\\") }
      .joinToString("\n").replace(":\"runtime_role\"", role)
    jdbc.execute(script)
  }
}
