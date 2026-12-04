package com.finops.payment

import com.finops.ledger.ReservationResult
import com.finops.outbox.grants
import com.finops.shared.sqlState
import com.finops.transfer.TransferResult
import com.finops.transfer.stageInverse
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test

@org.springframework.boot.test.context.SpringBootTest(properties = ["spring.flyway.target=15"])
internal class BalanceReservationDatabaseTest : BalanceReservationFixture() {
  @Test
  fun `BR-20 runtime can call guarded operations but cannot mutate payment or hold rows`() {
    val role = "reservation_runtime_test"
    grants(jdbc, role)
    installReservationGrants(role)
    jdbc.execute("create role reservation_ungranted_test")
    val payment = created(funded(1000))
    tx.executeWithoutResult {
      jdbc.execute("set local role $role")
      assertThat(sqlCommand(payment, 0, "RESERVE")).isEqualTo("RESERVED")
      assertThat(sqlCommand(payment, 1, "CANCEL")).isEqualTo("CANCELLED")
    }
    assertThat(row(payment.id)).containsEntry("lifecycle", "CANCELLED")
    val before = hold(payment.id)
    for (sql in listOf(
      "insert into finops.ledger_hold(payment_id) values (gen_random_uuid())",
      "update finops.ledger_hold set status = 'ACTIVE'",
      "delete from finops.ledger_hold",
      "truncate finops.ledger_hold",
      "update finops.payment set lifecycle = 'SUBMISSION_STARTED'",
    )) {
      val failure = catchThrowable {
        tx.executeWithoutResult {
          jdbc.execute("set local role $role")
          jdbc.execute(sql)
        }
      }
      assertThat(failure?.sqlState()).isEqualTo("42501")
    }
    assertThat(hold(payment.id)).isEqualTo(before)
    assertThat(
      jdbc.queryForObject(
        "select has_function_privilege('reservation_ungranted_test', ?, 'EXECUTE')",
        Boolean::class.java,
        "finops.change_balance_reservation(uuid,uuid,bigint,text)",
      ),
    ).isFalse()
  }

  @Test
  fun `BR-21 PostgreSQL rejects partial or mismatched payment and hold state at commit`() {
    val source = funded(10_000)
    val payment = created(source)
    val other = funded(10_000)
    for (variant in listOf("missing", "no-state", "source", "amount", "currency", "orphan", "duplicate", "cancelled")) {
      val failure = catchThrowable { stageInvalidPair(payment, source, other, variant) }
      assertThat(failure?.sqlState()).describedAs(variant).isEqualTo(
        when (variant) {
          "orphan" -> "23503"
          "duplicate" -> "23505"
          else -> "23514"
        },
      )
      assertThat(repository.find(payment.id)).isEqualTo(payment)
      assertThat(hold(payment.id)).isNull()
    }
    assertFunds(source, 10_000, 10_000)
  }

  private fun stageInvalidPair(
    payment: PaymentIntent,
    source: com.finops.account.AccountId,
    other: com.finops.account.AccountId,
    variant: String,
  ) {
    tx.executeWithoutResult {
      if (variant != "no-state") {
        val state = if (variant == "cancelled") "CANCELLED" else "RESERVED"
        jdbc.update("update finops.payment set lifecycle = ?, version = 1 where id = ?", state, payment.id.value)
      }
      if (variant != "missing") {
        val id = if (variant == "orphan") UUID.randomUUID() else payment.id.value
        val ledger = liability(if (variant == "source") other else source)
        val amount = if (variant == "amount") 426L else 425L
        val currency = if (variant == "currency") "JPY" else "EUR"
        repeat(if (variant == "duplicate") 2 else 1) {
          jdbc.update(
            "insert into finops.ledger_hold values (?, ?, ?, ?, 'ACTIVE', now(), now(), null)",
            id,
            ledger,
            currency,
            amount,
          )
        }
      }
    }
  }

  @Test
  fun `BR-22 permitted SQL reversal waits behind a hold and rejects a reserved debit`() {
    val role = "reservation_sql_debit_test"
    grants(jdbc, role)
    val sender = funded(1000)
    val recipient = active()
    val sent = send(sender, recipient, 1000) as TransferResult.Completed
    val original = sent.transfer
    val payment = created(recipient, money(800))
    val before = financial.capture()
    val (_, failure) = inCommitOrder({ payments.reserve(actor, payment.id, 0) }) {
      catchThrowable {
        tx.executeWithoutResult {
          jdbc.execute("set local role $role")
          stageInverse(jdbc, original.id.value, original.journalId.value, UUID.randomUUID())
        }
      }
    }
    assertThat(failure?.sqlState()).isEqualTo("23514")
    assertThat(failure).hasStackTraceContaining("Debit would spend reserved funds")
    assertThat(financial.capture()).isEqualTo(before)
    assertFunds(recipient, 1000, 200)

    verifyStaleWriterFails(role, original, recipient)
    assertThat(financial.capture()).isEqualTo(before)
    assertFunds(recipient, 1000, 100)
  }

  private fun verifyStaleWriterFails(
    role: String,
    original: com.finops.transfer.Transfer,
    recipient: com.finops.account.AccountId,
  ) {
    // Start the raw writer's snapshot before a second hold commits. It cannot authorize using that snapshot.
    val anotherHold = created(recipient, money(100))
    independentConnection().use { stale ->
      stale.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
      stale.autoCommit = false
      stale.createStatement().use { it.execute("select count(*) from finops.ledger_hold") }
      Executors.newSingleThreadExecutor().use { worker ->
        assertThat(
          worker.submit<ReservationResult> {
            payments.reserve(actor, anotherHold.id, 0)
          }.get(10, SECONDS),
        ).isInstanceOf(ReservationResult.Reserved::class.java)
      }
      val staleJdbc = org.springframework.jdbc.core.JdbcTemplate(
        org.springframework.jdbc.datasource.SingleConnectionDataSource(stale, true),
      )
      staleJdbc.execute("set local role $role")
      val rejected = catchThrowable {
        stageInverse(staleJdbc, original.id.value, original.journalId.value, UUID.randomUUID())
      }
      stale.rollback()
      assertThat(rejected?.sqlState()).isEqualTo("25001")
    }
  }

  @Test
  fun `BR-29 settlement fixture classification is unavailable to the ordinary runtime`() {
    val role = "reservation_no_settlement_test"
    grants(jdbc, role)
    installReservationGrants(role)
    val failure = catchThrowable {
      tx.executeWithoutResult {
        jdbc.execute("set local role $role")
        jdbc.update(
          "insert into finops.journal_entry values (?, 'PAYMENT_SETTLEMENT', ?, 'EUR', now(), now(), false)",
          UUID.randomUUID(),
          UUID.randomUUID(),
        )
      }
    }
    assertThat(failure?.sqlState()).isEqualTo("23514")
    assertThat(failure).hasStackTraceContaining("journal_entry_source_type_check")
  }

  private fun sqlCommand(payment: PaymentIntent, version: Long, operation: String) = jdbc.queryForObject(
    "select finops.change_balance_reservation(?, ?, ?, ?)",
    String::class.java,
    payment.id.value,
    actor.value,
    version,
    operation,
  )

  private fun installReservationGrants(role: String) {
    for (file in listOf("grant-payment-runtime.sql", "grant-balance-reservations-runtime.sql")) {
      val sql = Files.readString(Path.of("scripts", file))
        .lineSequence().filterNot { it.startsWith("\\") }.joinToString("\n").replace(":\"runtime_role\"", role)
      jdbc.execute(sql)
    }
  }
}
