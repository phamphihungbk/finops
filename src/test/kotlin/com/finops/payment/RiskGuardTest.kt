package com.finops.payment

import com.finops.ledger.JournalDetails
import com.finops.ledger.JournalEntryId
import com.finops.ledger.JournalSource
import com.finops.ledger.LedgerTransfers
import com.finops.outbox.OutboxAppender
import com.finops.outbox.OutboxEvent
import com.finops.risk.RiskEnvelope
import com.finops.risk.RiskKind
import com.finops.risk.RiskOutcome
import com.finops.risk.internal.riskJson
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.shared.sqlState
import com.finops.transfer.Transfer
import com.finops.transfer.TransferCommand
import com.finops.transfer.TransferId
import com.finops.transfer.TransferResult
import com.finops.transfer.internal.PostgresTransferRepository
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

internal class RiskGuardTest : RiskAssessmentFixture() {
  @Autowired private lateinit var repositoryTransfer: PostgresTransferRepository

  @Autowired private lateinit var ledgerTransfer: LedgerTransfers

  @Autowired private lateinit var outbox: OutboxAppender

  @Test
  fun `RA-17 RA-18 simulator signs typed decisions and rejects malformed or unauthorized requests`() = useSimulator {
    val payment = reserveIntent()
    val request = reserveRisk(payment)
    val raw = riskJson.writeValueAsString(request)
    assertThat(raw).doesNotContain(payment.intent.beneficiaryReference)
    val client = it.client()
    assertThat(client.decide(request)?.outcome).isEqualTo(RiskOutcome.ALLOW)
    assertThat(client.decide(request.copy(amountMinor = 1_000_001))?.outcome).isEqualTo(RiskOutcome.DENY)
    assertThat(http(it, raw, "wrong")).isEqualTo(401)
    assertThat(http(it, """{"unknown":true}""", RISK_TEST_CREDENTIAL)).isEqualTo(400)
    assertThat(http(it, raw.replaceFirst("{", """{"version":1,"""), RISK_TEST_CREDENTIAL)).isEqualTo(400)
  }

  @Test
  fun `RA-19 JVM and PostgreSQL encode the same immutable identities and exact minor units`() =
    useSimulator { simulator ->
      val unicode = (payments.create(actor, funded(30_000), "Café☕漢", money(2_000)) as PaymentCreation.Created).payment
      val inJvm = reserveRisk(unicode).fingerprint
      assertThat(
        observer.queryForObject(
          "select finops_risk.reservation_fingerprint(p) from finops.payment p where id = ?",
          String::class.java,
          unicode.id.value,
        ),
      ).isEqualTo(inJvm)
      verifyTransferVector()
      val request = reserveRisk(unicode)
      val signed = checkNotNull(simulator.client().decide(request))
      rejectReservation(unicode, signed.copy(fingerprint = "0".repeat(64)), "FR003")
      rejectReservation(unicode, signed.copy(amountMinor = 1), "FR003")
      val otherPayment = reserveIntent()
      rejectReservation(otherPayment, signed, "FR003")
      assertThat(charges()).isEmpty()
    }

  @Test
  fun `RA-20 RA-21 PostgreSQL rejects tampering wrong versions and exact expiry`() = useSimulator { simulator ->
    val payment = reserveIntent()
    val signed = checkNotNull(simulator.client().decide(reserveRisk(payment)))
    rejectReservation(payment, signed.copy(tag = "0".repeat(64)), "FR003")
    rejectReservation(payment, signed.copy(version = 2), "FR003")
    val explicit = signed.copy(issuedAtMs = signed.expiresAtMs + 1)
    rejectReservation(payment, explicit, "FR003")
    time(Instant.ofEpochMilli(signed.expiresAtMs))
    rejectReservation(payment, signed, "FR005")
    time(Instant.ofEpochMilli(signed.expiresAtMs - 1))
    tx.executeWithoutResult { stageReservation(payment, signed) }
    assertThat(charges()).hasSize(1)
  }

  @Test
  fun `RA-22 RA-23 overlapping keys verify and revocation immediately prevents new charges`() {
    val newKey = UUID.randomUUID()
    provision(newKey)
    RiskSimulatorProcess().use { old ->
      RiskSimulatorProcess(key = newKey).use { newer ->
        val oldCommand = transfer()
        val key = UUID.randomUUID()
        RiskTestWiring.client = old.client()
        val result = transfers.execute(actor, oldCommand, key) as TransferResult.Completed
        RiskTestWiring.client = newer.client()
        assertThat(
          transfers.execute(actor, transfer(), UUID.randomUUID()),
        ).isInstanceOf(TransferResult.Completed::class.java)
        observer.queryForList("select finops_risk.change_key(?, true, null)", RISK_TEST_KEY)
        RiskTestWiring.client = old.client()
        assertThat(transfers.execute(actor, transfer(), UUID.randomUUID()))
          .isEqualTo(TransferResult.Rejection.RISK_UNAVAILABLE)
        assertReplay(result, transfers.execute(actor, oldCommand, key) as TransferResult.Completed)
        assertThat(charges().map { it["key_id"] }).containsExactlyInAnyOrder(newKey, RISK_TEST_KEY)
      }
    }
  }

  @Test
  fun `RA-23 unknown and retired keys do not authorize a new operation`() {
    RiskSimulatorProcess(key = UUID.randomUUID()).use { unknown ->
      RiskTestWiring.client = unknown.client()
      assertThat(
        transfers.execute(actor, transfer(), UUID.randomUUID()),
      ).isEqualTo(TransferResult.Rejection.RISK_UNAVAILABLE)
    }
    useSimulator {
      observer.queryForList(
        "select finops_risk.change_key(?, false, ?)",
        RISK_TEST_KEY,
        java.time.OffsetDateTime.ofInstant(RISK_TEST_TIME, java.time.ZoneOffset.UTC),
      )
      assertThat(
        transfers.execute(actor, transfer(), UUID.randomUUID()),
      ).isEqualTo(TransferResult.Rejection.RISK_UNAVAILABLE)
    }
    assertThat(charges()).isEmpty()
  }

  @Test
  fun `RA-24 and RA-41 cap updates and revocation serialize with a committing admission`() = useSimulator {
    val command = transfer()
    val first = inCommitOrder({ transfers.execute(actor, command, UUID.randomUUID()) }) { policy(1, 1) }
    assertThat(first.first).isInstanceOf(TransferResult.Completed::class.java)
    assertThat(
      transfers.execute(actor, transfer(), UUID.randomUUID()),
    ).isEqualTo(TransferResult.Rejection.LIMIT_EXCEEDED)
    policy(100_000, 100_000)
    val second = transfer()
    val verdict = inCommitOrder({ transfers.execute(actor, second, UUID.randomUUID()) }) {
      observer.queryForList("select finops_risk.change_key(?, true, null)", RISK_TEST_KEY)
    }
    assertThat(verdict.first).isInstanceOf(TransferResult.Completed::class.java)
    assertThat(
      transfers.execute(actor, transfer(), UUID.randomUUID()),
    ).isEqualTo(TransferResult.Rejection.RISK_UNAVAILABLE)
    assertThat(charges().map { it["policy_version"] }.distinct()).hasSize(2)
  }

  @Test
  fun `RA-37 RA-39 permitted SQL cannot omit a charge or alter counters directly`() {
    val pay = reserveIntent()
    val command = transfer()
    withRiskRoles { roles ->
      val runtime = roles.getValue("runtime_role")
      val source = catchThrowable {
        tx.executeWithoutResult {
          jdbc.execute("set local role $runtime")
          jdbc.queryForObject(
            "select finops.change_balance_reservation(?, ?, ?, 'RESERVE')",
            String::class.java,
            pay.id.value,
            actor.value,
            pay.version,
          )
        }
      }
      assertThat(source?.sqlState()).isEqualTo("23514")
      assertThat(hold(pay.id)).isNull()
      assertThat(
        catchThrowable {
          tx.executeWithoutResult {
            jdbc.execute("set local role $runtime")
            stageTransfer(command, UUID.randomUUID())
          }
        }?.sqlState(),
      ).isEqualTo("23514")
      withRiskJdbc(runtime) { role ->
        for (relation in listOf("charge", "daily_usage")) assertWriteDenied(role, relation)
      }
    }
    assertThat(charges()).isEmpty()
    assertThat(usage()).isEmpty()
  }

  @Test
  fun `RA-38 a committed decision cannot be spent twice even by a newly signed command`() = useSimulator { simulator ->
    val payment = reserveIntent()
    val second = reserveIntent()
    val signed = checkNotNull(simulator.client().decide(reserveRisk(payment)))
    tx.executeWithoutResult { stageReservation(payment, signed) }
    val distinct = checkNotNull(simulator.client().decide(reserveRisk(second))).copy(decisionId = signed.decisionId)
    val reused = itWithValidTag(distinct)
    rejectReservation(second, reused, "FR003")
    assertThat(charges()).hasSize(1)
    assertThat(usage()).containsExactly(2_000L)
  }

  @Test
  fun `RA-25 RA-40 RA-42 live policy updates are attributed and ordinary roles cannot read keys`() = useSimulator {
    assertThat(
      transfers.execute(actor, transfer(), UUID.randomUUID()),
    ).isInstanceOf(TransferResult.Completed::class.java)
    val original = charges().single()
    withRiskRoles { roles ->
      val admin = roles.getValue("policy_admin")
      val runtime = roles.getValue("runtime_role")
      withRiskJdbc(admin) { sql ->
        val version = sql.queryForObject("select finops_risk.set_policy('EUR', 1000, 1000)", Long::class.java)
        assertThat(
          observer.queryForObject(
            "select actor from finops_risk.policy_version where version = ?",
            String::class.java,
            version,
          ),
        ).isEqualTo(admin)
      }
      for (role in listOf(runtime, admin)) withRiskJdbc(role, ::assertKeyDenied)
      withRiskJdbc(runtime) { sql ->
        assertThat(
          catchThrowable {
            sql.queryForList("select finops_risk.set_policy('EUR', 100000, 100000)")
          }?.sqlState(),
        ).isEqualTo("42501")
      }
    }
    assertThat(
      transfers.execute(actor, transfer(), UUID.randomUUID()),
    ).isEqualTo(TransferResult.Rejection.LIMIT_EXCEEDED)
    assertThat(charges()).containsExactly(original)
  }

  private fun assertWriteDenied(sql: org.springframework.jdbc.core.JdbcTemplate, relation: String) {
    for (statement in listOf(
      "delete from finops_risk.$relation",
      "insert into finops_risk.$relation default values",
      "update finops_risk.$relation set currency = 'EUR'",
    )) {
      assertThat(catchThrowable { sql.execute(statement) }?.sqlState()).isEqualTo("42501")
    }
  }

  private fun assertKeyDenied(sql: org.springframework.jdbc.core.JdbcTemplate) {
    val denied = catchThrowable { sql.queryForList("select * from finops_risk.verifier_key") }
    assertThat(denied?.sqlState()).isEqualTo("42501")
    assertThat(denied?.message).doesNotContain(java.util.HexFormat.of().formatHex(RISK_TEST_SECRET))
    assertThat(
      catchThrowable {
        sql.queryForList("select finops_risk.change_key(?, true, null)", RISK_TEST_KEY)
      }?.sqlState(),
    ).isEqualTo("42501")
  }

  private fun verifyTransferVector() {
    val command = transfer()
    val key = UUID.randomUUID()
    val max = transferRisk(command.copy(amount = Money.ofMinorUnits(Long.MAX_VALUE, Currency.EUR)), key)
    assertThat(max.fingerprint).matches("[0-9a-f]{64}")
    val sql = checkNotNull(
      observer.queryForObject(
        """
        select encode(sha256(finops_risk.frame('finops-risk-command-v1', 'TRANSFER', ?, ?, ?, ?, 'EUR', ?, ?)), 'hex')
        """.trimIndent(),
        String::class.java,
        actor.value.toString(),
        command.source.value.toString(),
        command.destination.value.toString(),
        Long.MAX_VALUE.toString(),
        command.reference.toString(),
        key.toString(),
      ),
    )
    assertThat(sql).isEqualTo(max.fingerprint)
  }

  private fun stageTransfer(command: TransferCommand, key: UUID) {
    val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
    val transfer = Transfer(TransferId(UUID.randomUUID()), command, actor, JournalEntryId(UUID.randomUUID()), now, now)
    val event = OutboxEvent(UUID.randomUUID(), "TransferCompleted", 1, transfer.id.value, now)
    checkNotNull(repositoryTransfer.claim(transfer, key, event.eventId))
    ledgerTransfer.post(
      command.source,
      command.destination,
      command.amount,
      JournalDetails(transfer.journalId, JournalSource.INTERNAL_TRANSFER, transfer.id.value, Currency.EUR, now, now),
    )
    outbox.append(event)
  }

  private fun stageReservation(payment: PaymentIntent, approval: RiskEnvelope) {
    assertThat(
      jdbc.queryForObject(
        "select finops.change_balance_reservation(?, ?, ?, 'RESERVE')",
        String::class.java,
        payment.id.value,
        actor.value,
        payment.version,
      ),
    ).isEqualTo("RESERVED")
    jdbc.queryForList(
      "select finops_risk.authorize(?, ?, ?::jsonb)",
      RiskKind.RESERVATION.name,
      payment.id.value,
      envelopeJson(approval),
    )
  }

  private fun rejectReservation(payment: PaymentIntent, approval: RiskEnvelope, state: String) {
    assertThat(catchThrowable { tx.executeWithoutResult { stageReservation(payment, approval) } }?.sqlState())
      .isEqualTo(state)
    assertThat(hold(payment.id)).isNull()
  }

  private fun itWithValidTag(envelope: RiskEnvelope): RiskEnvelope {
    val mac = javax.crypto.Mac.getInstance("HmacSHA256")
    mac.init(javax.crypto.spec.SecretKeySpec(RISK_TEST_SECRET, "HmacSHA256"))
    return envelope.copy(tag = java.util.HexFormat.of().formatHex(mac.doFinal(envelope.authenticatedBytes())))
  }

  private fun http(simulator: RiskSimulatorProcess, body: String, credential: String): Int {
    val request = HttpRequest.newBuilder(simulator.url.resolve("/v1/decisions"))
      .header("Content-Type", "application/json").header("Authorization", "Bearer $credential")
      .POST(HttpRequest.BodyPublishers.ofString(body)).build()
    return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
  }
}
