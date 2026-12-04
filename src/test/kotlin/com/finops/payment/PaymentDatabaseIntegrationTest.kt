package com.finops.payment

import com.finops.payment.internal.PaymentTransition
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

internal class PaymentDatabaseIntegrationTest : PaymentFixture() {
  @Test
  fun `restricted runtime can create and record evidence through guards but cannot write rows directly`() {
    installRuntimeRole()
    val source = source()
    val payment = checkNotNull(
      tx.execute {
        jdbc.execute("set local role payment_runtime_test")
        (payments.create(actor, source, beneficiary, amount) as PaymentCreation.Created).payment
      },
    )
    val submitted = submitted()
    tx.executeWithoutResult {
      jdbc.execute("set local role payment_runtime_test")
      val result = transitions.record(submitted.id, 0, PaymentObservation.Ambiguous(1))
      assertThat(result).isEqualTo(PaymentTransition.Recorded)
    }
    assertThat(repository.find(submitted.id)?.version).isEqualTo(1)
    for (sql in listOf(
      "update finops.payment set lifecycle = 'SUBMISSION_STARTED'",
      "update finops.payment set beneficiary_reference = 'other'",
      "insert into finops.payment (lifecycle) values ('SUBMISSION_STARTED')",
      "delete from finops.payment",
    )) {
      assertThatThrownBy {
        tx.executeWithoutResult {
          jdbc.execute("set local role payment_runtime_test")
          jdbc.execute(sql)
        }
      }.hasStackTraceContaining("permission denied")
    }
    assertThat(repository.find(payment.id)).isEqualTo(payment)
    assertThat(
      jdbc.queryForObject(
        "select has_function_privilege('payment_ungranted_test', ?, 'EXECUTE')",
        Boolean::class.java,
        "finops.record_payment_observation(uuid,bigint,uuid,text,bigint,text,text,bigint,bigint)",
      ),
    ).isFalse()
  }

  @Test
  fun `database guards reject malformed input and a duplicate provider ID`() {
    val payment = submitted()
    val original = row(payment.id)
    val malformed = jdbc.queryForObject(
      "select finops.record_payment_observation(?, 0, null, null, null, null, null, null, -1)",
      String::class.java,
      payment.id.value,
    )
    assertThat(malformed).isEqualTo("INVALID_INPUT")
    assertThatThrownBy {
      jdbc.queryForList(
        "select * from finops.create_payment_intent(?, ?, ?, ?, ?, ?, ?)",
        UUID.randomUUID(),
        payment.providerRequestId.value,
        actor.value,
        payment.sourceAccount.value,
        beneficiary,
        425,
        "EUR",
      )
    }.hasStackTraceContaining("payment_provider_request_id_key")
    assertThat(row(payment.id)).isEqualTo(original)
  }

  @Test
  fun `two independent transactions cannot both advance the same version`() {
    val payment = submitted()
    val original = row(payment.id)
    independentConnection().use { first ->
      first.autoCommit = false
      val holder = JdbcTemplate(SingleConnectionDataSource(first, true))
      val blocker = checkNotNull(holder.queryForObject("select pg_backend_pid()", Int::class.java))
      assertThat(recordTimeout(first, payment.id, 1)).isEqualTo("RECORDED")
      Executors.newSingleThreadExecutor().use { worker ->
        val competing = worker.submit<String> { independentConnection().use { recordTimeout(it, payment.id, 2) } }
        try {
          awaitBlocked(blocker)
          assertThat(row(payment.id)).isEqualTo(original)
          first.commit()
          assertThat(competing.get(8, SECONDS)).isEqualTo("VERSION_CONFLICT")
        } finally {
          first.rollback()
        }
      }
    }
    val loaded = checkNotNull(repository.find(payment.id))
    assertThat(loaded.version).isEqualTo(1)
    assertThat(loaded.latestAmbiguity).isEqualTo(PaymentObservation.Ambiguous(1))
  }

  @Test
  fun `a failure after provisional update leaves no durable row change`() {
    val payment = submitted()
    val original = row(payment.id)
    assertThatThrownBy {
      tx.executeWithoutResult {
        assertThat(transitions.record(payment.id, 0, evidence(payment, 1, ProviderOutcome.SUCCEEDED)))
          .isEqualTo(PaymentTransition.Recorded)
        assertThat(row(payment.id)).isEqualTo(original)
        error("synthetic failure after payment update")
      }
    }.hasMessage("synthetic failure after payment update")
    assertThat(row(payment.id)).isEqualTo(original)
  }

  private fun installRuntimeRole() {
    jdbc.execute("create role payment_ungranted_test; create role payment_runtime_test")
    jdbc.execute("grant select on finops.account to payment_runtime_test")
    val grants = Files.readString(Path.of("scripts/grant-payment-runtime.sql"))
      .lineSequence().filterNot { it.startsWith("\\") }.joinToString("\n")
      .replace(":\"runtime_role\"", "payment_runtime_test")
    jdbc.execute(grants)
  }

  private fun recordTimeout(connection: Connection, id: PaymentId, attempt: Long): String = checkNotNull(
    JdbcTemplate(SingleConnectionDataSource(connection, true)).queryForObject(
      "select finops.record_payment_observation(?, 0, null, null, null, null, null, null, ?)",
      String::class.java,
      id.value,
      attempt,
    ),
  )

  private fun awaitBlocked(blocker: Int) {
    val deadline = System.nanoTime() + SECONDS.toNanos(8)
    while (System.nanoTime() < deadline) {
      if (observer.queryForObject(
          "select exists (select 1 from pg_stat_activity where ? = any(pg_blocking_pids(pid)))",
          Boolean::class.java,
          blocker,
        ) == true
      ) {
        return
      }
      Thread.sleep(10)
    }
    error("Competing payment write never waited on the first transaction")
  }
}
