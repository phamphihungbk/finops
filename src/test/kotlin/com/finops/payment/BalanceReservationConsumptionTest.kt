package com.finops.payment

import com.finops.shared.sqlState
import com.finops.transfer.TransferResult
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest(properties = ["spring.flyway.target=15", "finops.test.fixture=settlement-consumption"])
internal class BalanceReservationConsumptionTest : BalanceReservationFixture() {
  @BeforeEach
  fun permitFixtureJournalInIsolatedDatabase() {
    jdbc.execute(
      """
      alter table finops.journal_entry drop constraint journal_entry_source_type_check;
      alter table finops.journal_entry add constraint journal_entry_source_type_check
        check (source_type in ('SIMULATED_FUNDING', 'INTERNAL_TRANSFER', 'TRANSFER_REVERSAL', 'PAYMENT_SETTLEMENT'))
      """.trimIndent(),
    )
  }

  @Test
  fun `BR-23 exact fixture settlement consumes the hold and moves booked funds atomically`() {
    val payment = readyToSettle()
    val before = financial.capture()
    val journal = settle(payment)
    assertThat(row(payment.id)).containsEntry("lifecycle", "SETTLED")
    assertThat(hold(payment.id)).containsEntry("status", "CONSUMED").containsEntry("consumption_journal_id", journal)
    assertFunds(payment.sourceAccount, 2000, 2000)
    val after = financial.capture()
    after.assertHistoryPreserved(before)
    assertThat(after.journals).hasSize(before.journals.size + 1)
    assertThat(after.events).isEqualTo(before.events)
  }

  @Test
  fun `BR-24 missing wrong and reused fixture settlement links cannot commit`() {
    val payment = readyToSettle()
    val other = funded(10_000)
    val liability = liability(payment.sourceAccount)
    val persisted = financial.capture()
    val held = hold(payment.id)
    for (variant in listOf(
      Settlement(journal = null),
      Settlement(amount = 7999),
      Settlement(reference = UUID.randomUUID()),
      Settlement(debit = liability(other)),
      Settlement(currency = "JPY"),
      Settlement(seal = false),
    )) {
      val failure = catchThrowable { settle(payment, variant) }
      assertThat(failure?.sqlState()).describedAs(variant.toString()).isIn("23503", "23514")
      assertThat(hold(payment.id)).isEqualTo(held)
      assertThat(financial.capture()).isEqualTo(persisted)
    }
    val journal = settle(payment)
    val once = financial.capture()
    assertThat(catchThrowable { settle(payment) }?.sqlState()).isIn("23505", "23514")

    val second = readyToSettle()
    assertThat(
      catchThrowable {
        tx.executeWithoutResult {
          jdbc.update(
            "update finops.ledger_hold set status = 'CONSUMED', consumption_journal_id = ? where payment_id = ?",
            journal,
            second.id.value,
          )
        }
      }?.sqlState(),
    ).isEqualTo("23505")
    financial.capture().assertHistoryPreserved(once)
    assertThat(hold(second.id)).containsEntry("status", "ACTIVE")
    assertThat(hold(payment.id)).containsEntry("ledger_account_id", liability)
    assertFunds(payment.sourceAccount, 2000, 2000)
  }

  @Test
  fun `BR-25 a rollback after sealing restores both the held funds and booked balance`() {
    val payment = readyToSettle()
    val original = financial.capture()
    val activeHold = hold(payment.id)
    val initial = row(payment.id)
    val fault = catchThrowable {
      settle(payment, afterSeal = {
        assertThat(hold(payment.id)).isEqualTo(activeHold)
        assertThat(row(payment.id)).isEqualTo(initial)
        error("test failure after seal")
      })
    }
    assertThat(fault).hasMessage("test failure after seal")
    assertThat(financial.capture()).isEqualTo(original)
    assertThat(hold(payment.id)).isEqualTo(activeHold)
    assertThat(row(payment.id)).isEqualTo(initial)
    assertFunds(payment.sourceAccount, 10_000, 2000)
  }

  @Test
  fun `BR-25 a debit competing with fixture consumption never sees released unposted funds`() {
    for (settleFirst in listOf(false, true)) {
      val payment = readyToSettle()
      val destination = active()
      val consume = { settle(payment) }
      val spend = { send(payment.sourceAccount, destination, 2000) }
      val transfer = if (settleFirst) inCommitOrder(consume, spend).second else inCommitOrder(spend, consume).first
      assertThat(transfer).isInstanceOf(TransferResult.Completed::class.java)
      assertFunds(payment.sourceAccount, 0, 0)
      assertFunds(destination, 2000, 2000)
      assertThat(hold(payment.id)).containsEntry("status", "CONSUMED")
    }
  }

  private fun readyToSettle(): PaymentIntent {
    val payment = created(funded(10_000), money(8000))
    payments.reserve(actor, payment.id, 0)
    jdbc.update(
      """
      update finops.payment set lifecycle = 'SUBMISSION_STARTED', provider_outcome = 'SUCCEEDED',
        provider_revision = 1, version = 2, simulator_instance_id = gen_random_uuid(),
        submission_fence_hash = sha256(uuid_send(gen_random_uuid())), submission_attempt = 1 where id = ?
      """.trimIndent(),
      payment.id.value,
    )
    return checkNotNull(repository.find(payment.id))
  }

  private data class Settlement(
    val journal: UUID? = UUID.randomUUID(),
    val reference: UUID? = null,
    val debit: UUID? = null,
    val amount: Long = 8000,
    val currency: String = "EUR",
    val seal: Boolean = true,
  )

  private fun settle(payment: PaymentIntent, shape: Settlement = Settlement(), afterSeal: () -> Unit = {}): UUID {
    tx.executeWithoutResult {
      val source = payment.sourceAccount.value
      val ledgerId = liability(payment.sourceAccount)
      jdbc.queryForObject("select id from finops.account where id = ? for update", UUID::class.java, source)
      jdbc.queryForObject(
        "select booked_minor from finops.ledger_account_balance where ledger_account_id = ? for update",
        Long::class.java,
        ledgerId,
      )
      jdbc.queryForObject("select id from finops.payment where id = ? for update", UUID::class.java, payment.id.value)
      stageHeader(payment, shape)
      jdbc.update(
        "update finops.ledger_hold set status = 'CONSUMED', consumption_journal_id = ? where payment_id = ?",
        shape.journal,
        payment.id.value,
      )
      jdbc.update(
        "update finops.payment set lifecycle = 'SETTLED', version = version + 1 where id = ?",
        payment.id.value,
      )
      val cash = UUID.fromString("00000000-0000-4000-8000-000000000001")
      jdbc.update(
        """
        insert into finops.ledger_posting values (?, 1, ?, ?, 'DEBIT', ?), (?, 2, ?, ?, 'CREDIT', ?)
        """.trimIndent(),
        shape.journal, shape.debit ?: ledgerId, shape.currency, shape.amount,
        shape.journal, cash, shape.currency, shape.amount,
      )
      if (shape.seal) jdbc.update("update finops.journal_entry set sealed = true where id = ?", shape.journal)
      afterSeal()
    }
    return checkNotNull(shape.journal)
  }
  private fun stageHeader(payment: PaymentIntent, shape: Settlement) {
    if (shape.journal != null) {
      jdbc.update(
        "insert into finops.journal_entry values (?, 'PAYMENT_SETTLEMENT', ?, ?, now(), now(), false)",
        shape.journal,
        shape.reference ?: payment.id.value,
        shape.currency,
      )
    }
  }
}
