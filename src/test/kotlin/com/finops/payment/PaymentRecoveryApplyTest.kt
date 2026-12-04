package com.finops.payment

import com.finops.ledger.PaymentEffect
import com.finops.payment.internal.recovery.RecoveryStatus
import com.finops.shared.sqlState
import java.time.Duration
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener
import org.springframework.transaction.TransactionSystemException

internal class PaymentRecoveryApplyTest : PaymentRecoveryFixture() {
  @Test
  fun `PR-12 PR-17 PR-18 PR-32 committed outcome and reversal evidence can be applied without provider HTTP`() {
    val waiting = start().payment
    val succeeded = terminal(ProviderOutcome.SUCCEEDED)
    val rejected = terminal(ProviderOutcome.REJECTED)
    val noHttp = worker()
    noHttp.poll()
    noHttp.poll()
    noHttp.poll()
    assertThat(work(waiting)["attempts"]).isEqualTo(0)
    assertThat(work(succeeded)["state"]).isEqualTo("COMPLETE")
    assertThat(work(rejected)["state"]).isEqualTo("COMPLETE")
    assertThat(hold(succeeded.id)?.get("status")).isEqualTo("CONSUMED")
    assertThat(hold(rejected.id)?.get("status")).isEqualTo("RELEASED")
    assertFunds(succeeded.sourceAccount, 2_000, 2_000)
    assertFunds(rejected.sourceAccount, 10_000, 10_000)
    assertFunds(waiting.sourceAccount, 10_000, 2_000)

    val before = financial.capture()
    noHttp.poll()
    assertThat(financial.capture()).isEqualTo(before)
    assertThat(observer.queryForList("select id from finops.payment_recovery where kind = 'REVERSAL'")).isEmpty()
    val settled = reload(succeeded)
    val verified = storedConfirmation(settled)
    noHttp.poll()
    assertThat(work(settled, "REVERSAL")["state"]).isEqualTo("COMPLETE")
    assertThat(settlement.reverse(settled.id, verified.reversalId, settled.version))
      .isInstanceOf(PaymentEffect.Reversed::class.java)
    assertThat(hold(succeeded.id)?.get("status")).isEqualTo("CONSUMED")
    assertFunds(succeeded.sourceAccount, 10_000, 10_000)
    assertThat(
      observer.queryForObject(
        "select count(*) from finops.payment_reversal where payment_id = ?",
        Long::class.java,
        settled.id.value,
      ),
    ).isEqualTo(1L)
  }

  @Test
  fun `PR-18 PR-19 PR-23 a precommit database failure rolls back funds and work while preserving evidence`() {
    val payment = terminal(ProviderOutcome.SUCCEEDED)
    val before = financial.capture()
    val evidence = row(payment.id)
    val processor = worker()
    listen(object : TransactionExecutionListener {
      override fun beforeCommit(transaction: TransactionExecution) {
        if (transaction.transactionName != "payment-recovery-apply") return
        assertThat(
          jdbc.queryForObject(
            "select state from finops.payment_recovery where id = ?",
            String::class.java,
            workId(payment),
          ),
        ).isEqualTo("COMPLETE")
        assertThat(work(payment)["state"]).isEqualTo("READY")
        assertThat(financial.capture()).isEqualTo(before)
        jdbc.execute(
          "do $$ begin raise exception 'Synthetic transient apply failure' using errcode = '40001'; end $$",
        )
      }
    }) { processor.poll() }
    assertThat(financial.capture()).isEqualTo(before)
    assertThat(row(payment.id)).isEqualTo(evidence)
    assertThat(work(payment)["state"]).isEqualTo("READY")
    assertThat(dueTime(payment)).isAfter(databaseNow())
    assertFunds(payment.sourceAccount, 10_000, 2_000)
    expire(payment)
    makeDue(payment)
    processor.poll()
    assertThat(work(payment)["state"]).isEqualTo("COMPLETE")
    assertFunds(payment.sourceAccount, 2_000, 2_000)
  }

  @Test
  fun `PR-20 PostgreSQL rolls back staged completion and financial writes when the lease expires before commit`() {
    val payment = terminal(ProviderOutcome.SUCCEEDED)
    val before = financial.capture()
    val claim =
      checkNotNull(recovery.claim(UUID.randomUUID(), false, true, settings.copy(lease = Duration.ofSeconds(2))))
    listen(object : TransactionExecutionListener {
      override fun beforeCommit(transaction: TransactionExecution) {
        if (transaction.transactionName != "payment-recovery-apply") return
        assertThat(
          jdbc.queryForObject(
            "select state from finops.payment_recovery where id = ?",
            String::class.java,
            claim.id,
          ),
        ).isEqualTo("COMPLETE")
        val wait = observer.queryForObject(
          "select greatest(0, extract(epoch from (lease_until - clock_timestamp()))) " +
            "from finops.payment_recovery where id = ?",
          Double::class.java,
          claim.id,
        )
        jdbc.execute("select pg_sleep(${checkNotNull(wait)} + 0.02)")
      }
    }) {
      assertThat(catchThrowable { recovery.apply(claim, budget) }?.sqlState()).isEqualTo("55000")
    }
    assertThat(work(payment)["state"]).isEqualTo("READY")
    assertThat(row(payment.id)["provider_outcome"]).isEqualTo("SUCCEEDED")
    assertThat(financial.capture()).isEqualTo(before)
    assertFunds(payment.sourceAccount, 10_000, 2_000)
  }

  @Test
  fun `PR-21 lost apply commit response leaves the saved effect and completion visible without posting twice`() {
    val payment = terminal(ProviderOutcome.SUCCEEDED)
    listen(object : TransactionExecutionListener {
      override fun afterCommit(transaction: TransactionExecution, failure: Throwable?) {
        if (transaction.transactionName == "payment-recovery-apply") {
          throw TransactionSystemException("Synthetic lost apply response")
        }
      }
    }) { worker().poll() }
    assertThat(work(payment)["state"]).isEqualTo("COMPLETE")
    val committed = financial.capture()
    worker().poll()
    assertThat(financial.capture()).isEqualTo(committed)
    assertThat(work(payment)["attempts"]).isEqualTo(1)
    assertFunds(payment.sourceAccount, 2_000, 2_000)
  }

  @Test
  fun `PR-22 an explicit authorized apply and reversal are recognized after they win`() {
    val never = RecoveryStatus { _, _, _, _ -> error("Recovery called provider to confirm an existing effect") }
    for (outcome in listOf(ProviderOutcome.SUCCEEDED, ProviderOutcome.REJECTED)) {
      val payment = terminal(outcome)
      assertThat(apply(payment)).isNotInstanceOf(PaymentEffect.Rejection::class.java)
      val before = financial.capture()
      worker(never, apply = false).poll()
      assertThat(work(payment)["state"]).isEqualTo("COMPLETE")
      assertThat(financial.capture()).isEqualTo(before)
    }
    val payment = settled()
    val verified = storedConfirmation(payment)
    assertThat(settlement.reverse(payment.id, verified.reversalId, payment.version))
      .isInstanceOf(PaymentEffect.Reversed::class.java)
    val before = financial.capture()
    worker(never, apply = false).poll()
    assertThat(work(payment, "REVERSAL")["state"]).isEqualTo("COMPLETE")
    assertThat(financial.capture()).isEqualTo(before)
  }

  @Test
  fun `PR-33 deliberately disabled local apply waits without a claim and resumes on activation`() {
    val payment = terminal(ProviderOutcome.SUCCEEDED)
    val existing = settled()
    storedConfirmation(existing)
    val never = RecoveryStatus { _, _, _, _ -> error("Committed evidence reached HTTP") }
    worker(never, apply = false).poll()
    assertThat(work(payment)["attempts"]).isEqualTo(0)
    assertThat(work(existing, "REVERSAL")["attempts"]).isEqualTo(0)
    assertFunds(payment.sourceAccount, 10_000, 2_000)
    val enabled = worker()
    enabled.poll()
    enabled.poll()
    assertThat(work(payment)["state"]).isEqualTo("COMPLETE")
    assertThat(work(existing, "REVERSAL")["state"]).isEqualTo("COMPLETE")
  }
}
