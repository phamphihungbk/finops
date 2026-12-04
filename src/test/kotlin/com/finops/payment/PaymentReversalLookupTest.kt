package com.finops.payment

import com.finops.ledger.PaymentEffect
import com.finops.payment.internal.provider.HttpFailure
import com.finops.payment.internal.provider.INSTANCE_HEADER
import com.finops.payment.internal.provider.PaymentSubmissionService
import com.finops.payment.internal.provider.ProviderSettings
import com.finops.payment.internal.provider.SimulatorHttpClient
import com.finops.payment.internal.provider.SubmissionResult
import com.finops.payment.internal.provider.SubmissionStore
import com.finops.payment.internal.settlement.PaymentReversalLookup
import com.finops.payment.internal.settlement.ReversalLookupResult
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

internal class PaymentReversalLookupTest : SettlementFixture() {
  @Autowired private lateinit var submissions: SubmissionStore

  @Test
  fun `PS-14 PS-17 real pinned HTTP confirms success and reversal before their separate financial effects`() {
    val payment = reserved()
    ReversalSimulatorProcess(payment.providerRequestId).use { simulator ->
      val config = settings(simulator.url)
      val client = SimulatorHttpClient(config, FIXTURE_CREDENTIAL)
      val submit = PaymentSubmissionService(config, client, submissions)
      assertThat(submit.submit(actor, payment.id, payment.version)).isInstanceOf(SubmissionResult.Confirmed::class.java)
      assertThat(apply(reload(payment))).isInstanceOf(PaymentEffect.Settled::class.java)
      val lookup = lookup(simulator)
      val verified = controlledLookup(payment, simulator, lookup, during = { assertUnlocked(payment) })
      assertThat(verified).isEqualTo(ReversalLookupResult.Confirmed(confirmationFor(payment, simulator.reversal)))
      assertThat(reload(payment).lifecycle).isEqualTo(PaymentLifecycle.SETTLED)
      val evidence = assertStoredReversal(payment)
      assertThat(controlledLookup(payment, simulator, lookup)).isEqualTo(verified)
      assertThat(assertStoredReversal(payment)).isEqualTo(evidence)
      assertThat(settlement.reverse(payment.id, simulator.reversal, reload(payment).version))
        .isInstanceOf(PaymentEffect.Reversed::class.java)
      assertThat(controlledLookup(payment, simulator, lookup)).isEqualTo(verified)
    }
  }

  @Test
  fun `PS-15 PS-18 unavailable or conflicting HTTP confirmation does not change stored evidence or money`() {
    val reserved = reserved()
    ReversalSimulatorProcess(reserved.providerRequestId).use { simulator ->
      apply(withEvidence(reserved, ProviderOutcome.SUCCEEDED, simulator.instance))
      val payment = reload(reserved)
      val lookup = lookup(simulator)
      val before = financial.capture()
      for (variant in listOf("amount", "currency", "request")) {
        assertThat(controlledLookup(payment, simulator, lookup, variant))
          .isEqualTo(ReversalLookupResult.ProviderFailure(HttpFailure.INVALID_RESPONSE))
      }
      assertThat(
        controlledLookup(payment, simulator, lookup, "missing"),
      ).isEqualTo(ReversalLookupResult.Rejection.UNAVAILABLE)
      assertThat(lookup(simulator, "wrong-token").lookup(payment.id))
        .isEqualTo(ReversalLookupResult.ProviderFailure(HttpFailure.AUTHENTICATION))
      assertThat(controlledLookup(payment, simulator, lookup))
        .isEqualTo(ReversalLookupResult.Confirmed(confirmationFor(payment, simulator.reversal)))
      val saved = assertStoredReversal(payment)
      assertThat(
        controlledLookup(payment, simulator, lookup, "identity"),
      ).isEqualTo(ReversalLookupResult.Rejection.CONFLICT)
      assertThat(assertStoredReversal(payment)).isEqualTo(saved)
      assertThat(financial.capture()).isEqualTo(before)
    }
  }

  @Test
  fun `PS-15 PS-16 replacement is never adopted and an unsettled payment causes no lookup`() {
    val reserved = reserved()
    ReversalSimulatorProcess(reserved.providerRequestId).use { first ->
      assertThat(lookup(first).lookup(reserved.id)).isEqualTo(ReversalLookupResult.Rejection.INELIGIBLE)
      assertThat(first.noLookup()).isTrue()
      apply(withEvidence(reserved, ProviderOutcome.SUCCEEDED, first.instance))
      first.close()
      ReversalSimulatorProcess(reserved.providerRequestId, port = first.port).use { replacement ->
        assertThat(lookup(replacement).lookup(reserved.id))
          .isEqualTo(ReversalLookupResult.ProviderFailure(HttpFailure.INSTANCE_MISMATCH))
        assertThat(replacement.noLookup()).isTrue()
        assertThat(reload(reserved).lifecycle).isEqualTo(PaymentLifecycle.SETTLED)
      }
    }
  }

  @Test
  fun `PS-19 normal reversal endpoint is authenticated and read only`() {
    val request = ProviderRequestId(UUID.randomUUID())
    SimulatorProcess(request.value, normal = true).use { simulator ->
      val client = SimulatorHttpClient(settings(simulator.url), FIXTURE_CREDENTIAL)
      val pin = (client.identity(budget) as com.finops.payment.internal.provider.SimulatorReply.Received).value
      val path = simulator.url.resolve("/v1/operations/${request.value}/reversal")
      val http = HttpClient.newHttpClient()
      val anonymous = HttpRequest.newBuilder(path).timeout(budget).GET().build()
      assertThat(http.send(anonymous, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401)
      val authorized = HttpRequest.newBuilder(path).timeout(budget)
        .header("Authorization", "Bearer $FIXTURE_CREDENTIAL").header(INSTANCE_HEADER, pin.toString())
      assertThat(
        http.send(authorized.GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode(),
      ).isEqualTo(404)
      assertThat(
        http.send(
          authorized.POST(HttpRequest.BodyPublishers.noBody()).build(),
          HttpResponse.BodyHandlers.discarding(),
        ).statusCode(),
      ).isEqualTo(404)
    }
  }

  private fun settings(url: URI) = ProviderSettings(url, attempt = Duration.ofSeconds(4))

  private fun lookup(process: ReversalSimulatorProcess, credential: String = FIXTURE_CREDENTIAL) =
    settings(process.url).let { PaymentReversalLookup(it, SimulatorHttpClient(it, credential), confirmation) }

  private fun controlledLookup(
    payment: PaymentIntent,
    process: ReversalSimulatorProcess,
    lookup: PaymentReversalLookup,
    mode: String = "valid",
    during: () -> Unit = {},
  ): ReversalLookupResult = Executors.newSingleThreadExecutor().use { worker ->
    val result = worker.submit<ReversalLookupResult> { lookup.lookup(payment.id) }
    process.awaitLookup()
    try {
      during()
    } finally {
      process.respond(mode)
    }
    result.get(8, SECONDS)
  }

  private fun assertUnlocked(payment: PaymentIntent) = independentConnection().use { connection ->
    connection.autoCommit = false
    val observer = JdbcTemplate(SingleConnectionDataSource(connection, true))
    observer.queryForObject(
      "select id from finops.payment where id = ? for update nowait",
      UUID::class.java,
      payment.id.value,
    )
    observer.queryForObject(
      "select id from finops.account where id = ? for update nowait",
      UUID::class.java,
      payment.sourceAccount.value,
    )
    observer.queryForObject(
      "select ledger_account_id from finops.ledger_account_balance where ledger_account_id = ? for update nowait",
      UUID::class.java,
      liability(payment.sourceAccount),
    )
    connection.rollback()
  }
}
