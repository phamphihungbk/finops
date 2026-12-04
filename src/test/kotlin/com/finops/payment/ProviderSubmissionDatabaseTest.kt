package com.finops.payment

import com.finops.ledger.ReservationResult
import com.finops.payment.internal.provider.SubmissionPin
import com.finops.payment.internal.provider.SubmissionStore
import com.finops.shared.sqlState
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

internal class ProviderSubmissionDatabaseTest : BalanceReservationFixture() {
  @Autowired private lateinit var store: SubmissionStore
  private val budget = Duration.ofSeconds(3)

  @Test
  fun `PI-07 PI-08 PI-09 lock ordering serializes block cancel and start in both orders`() {
    for (block in listOf(false, true)) {
      for (startFirst in listOf(false, true)) {
        val payment = reserved()
        val start = { store.start(SubmissionPin(payment, UUID.randomUUID()), payment.version, budget) }
        val update = {
          if (block) {
            accounts.transition(payment.sourceAccount, com.finops.account.internal.AccountAction.BLOCK)
          } else {
            payments.cancel(actor, payment.id, payment.version)
          }
        }
        val actual = if (startFirst) inCommitOrder(start, update).first else inCommitOrder(update, start).second
        assertThat(actual).isEqualTo(
          when {
            startFirst -> "STARTED"
            block -> "SOURCE_INELIGIBLE"
            else -> "ILLEGAL_TRANSITION"
          },
        )
        assertThat(hold(payment.id)).containsEntry("status", if (!startFirst && !block) "RELEASED" else "ACTIVE")
      }
    }
  }

  @Test
  fun `PI-09 racing starts allocate exactly one attempt and decline a later invocation fence`() {
    val payment = reserved()
    val winner = SubmissionPin(payment, UUID.randomUUID())
    val loser = SubmissionPin(payment, winner.instance)
    val (first, second) = inCommitOrder({ store.start(winner, 1, budget) }) { store.start(loser, 1, budget) }
    assertThat(first).isEqualTo("STARTED")
    assertThat(second).isEqualTo("ALREADY_STARTED")
    assertThat(store.allocate(loser, 1, budget)).isZero()
    assertThat(store.allocate(winner, 1, budget)).isEqualTo(2)
    assertThat(store.allocate(winner, 1, budget)).isZero()
  }

  @Test
  fun `PI-10 failed guarded start rolls back all metadata and keeps the hold active`() {
    val payment = reserved()
    val pin = SubmissionPin(payment, UUID.randomUUID())
    val before = row(payment.id)
    withPaymentWriteFailure(payment, "23514", "after") {
      val failure = catchThrowable { store.start(pin, 1, budget) }
      assertThat(failure?.sqlState()).isEqualTo("23514")
    }
    assertThat(row(payment.id)).isEqualTo(before)
    assertThat(hold(payment.id)).containsEntry("status", "ACTIVE")
  }

  @Test
  fun `PI-32 restricted PostgreSQL role can execute guards but not edit submission data directly`() {
    val role = "provider_submission_test"
    jdbc.execute("create role $role")
    for (file in listOf(
      "grant-payment-runtime.sql",
      "grant-balance-reservations-runtime.sql",
      "grant-provider-submission-runtime.sql",
    )) {
      jdbc.execute(
        Files.readString(Path.of("scripts", file)).lineSequence().filterNot { it.startsWith("\\") }
          .joinToString("\n").replace(":\"runtime_role\"", role),
      )
    }
    val payment = reserved()
    tx.executeWithoutResult {
      jdbc.execute("set local role $role")
      val started = jdbc.queryForObject(
        "select finops.start_payment_submission(?, ?, 1, ?, ?)",
        String::class.java,
        payment.id.value,
        actor.value,
        UUID.randomUUID(),
        UUID.randomUUID(),
      )
      assertThat(started).isEqualTo("STARTED")
    }
    for (sql in listOf(
      "update finops.payment set submission_attempt = 99",
      "update finops.ledger_hold set status = 'RELEASED'",
    )) {
      val failure = catchThrowable {
        tx.executeWithoutResult {
          jdbc.execute("set local role $role")
          jdbc.execute(sql)
        }
      }
      assertThat(failure?.sqlState()).isEqualTo("42501")
    }
  }

  private fun reserved(): PaymentIntent {
    val payment = created(funded(1000))
    check(payments.reserve(actor, payment.id, 0) is ReservationResult.Reserved)
    return checkNotNull(repository.find(payment.id))
  }
}
