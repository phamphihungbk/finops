package com.finops.payment

import com.finops.payment.internal.provider.HttpFailure
import com.finops.payment.internal.provider.INSTANCE_HEADER
import com.finops.payment.internal.provider.ProviderSettings
import com.finops.payment.internal.provider.ProviderWire
import com.finops.payment.internal.provider.SimulatorHttpClient
import com.finops.payment.internal.provider.SimulatorReply
import com.finops.shared.Currency
import com.finops.shared.Money
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class ProviderHttpContractTest {
  private val http = HttpClient.newHttpClient()
  private val timeout = Duration.ofSeconds(2)
  private val intent = ProviderIntent("opaque-beneficiary", Money.ofMinorUnits(125, Currency.EUR))

  @Test
  fun `PI-13 PI-20 identity submit and status authenticate and the normal process lacks test controls`() {
    SimulatorProcess(UUID.randomUUID(), normal = true).use { server ->
      val id = ProviderRequestId(UUID.randomUUID())
      val client = SimulatorHttpClient(ProviderSettings(server.url), FIXTURE_CREDENTIAL)
      val instance = (client.identity(timeout) as SimulatorReply.Received).value
      for ((method, path) in listOf(
        "GET" to "/v1/identity",
        "GET" to "/v1/operations/${id.value}",
        "POST" to "/v1/operations/${id.value}",
      )) {
        assertThat(raw(server.url, method, path, instance, input = RequestInput(credential = null))).isEqualTo(401)
      }
      assertThat(raw(server.url, "POST", "/v1/test/advance", instance)).isEqualTo(404)
      assertThat(raw(server.url, "POST", "/v1/test/fault", instance)).isEqualTo(404)
      assertThat(client.status(instance, id, intent, timeout)).isEqualTo(SimulatorReply.Received(null))
    }
  }

  @Test
  fun `PI-14 strict submission rejects invalid fields and versions before binding`() {
    SimulatorProcess(UUID.randomUUID(), normal = true).use { server ->
      val id = ProviderRequestId(UUID.randomUUID())
      val client = SimulatorHttpClient(ProviderSettings(server.url), FIXTURE_CREDENTIAL)
      val instance = (client.identity(timeout) as SimulatorReply.Received).value
      val path = "/v1/operations/${id.value}"
      for (json in listOf(
        """{"beneficiaryReference":"b","amountMinor":1,"currency":"EUR","customerId":"extra"}""",
        """{"beneficiaryReference":"b","amountMinor":1,"currency":"EUR","amountMinor":2}""",
        """{"beneficiaryReference":"b","amountMinor":"1","currency":"EUR"}""",
        """{"beneficiaryReference":"b","amountMinor":-1,"currency":"EUR"}""",
        """{"amountMinor":1,"currency":"EUR"}""",
        """{"beneficiaryReference":"b","amountMinor":1,"currency":"UNKNOWN"}""",
      )) {
        assertThat(raw(server.url, "POST", path, instance, RequestInput(body = json))).isEqualTo(400)
        assertThat(client.status(instance, id, intent, timeout)).isEqualTo(SimulatorReply.Received(null))
      }
      assertThat(raw(server.url, "POST", path.replace("/v1/", "/v2/"), instance)).isEqualTo(404)
      assertThat(raw(server.url, "POST", "/v1/operations/invalid", instance)).isEqualTo(400)
      val submission = ProviderWire.submit(intent).decodeToString()
      assertThat(submission).containsOnlyOnce("beneficiaryReference").containsOnlyOnce("amountMinor")
        .containsOnlyOnce("currency").doesNotContain("customerId", "paymentId", "accountId", "holdId")
    }
  }

  @Test
  fun `PI-16 PI-17 PI-19 wrong pin cannot bind on a new process and matching retries return one snapshot`() {
    val id = ProviderRequestId(UUID.randomUUID())
    val old = SimulatorProcess(id.value, normal = true).use {
      val client = SimulatorHttpClient(ProviderSettings(it.url), FIXTURE_CREDENTIAL)
      (client.identity(timeout) as SimulatorReply.Received).value
    }
    SimulatorProcess(id.value, normal = true).use { server ->
      val client = SimulatorHttpClient(ProviderSettings(server.url), FIXTURE_CREDENTIAL)
      val instance = (client.identity(timeout) as SimulatorReply.Received).value
      assertThat(instance).isNotEqualTo(old)
      assertThat(
        client.submit(old, id, intent, timeout),
      ).isEqualTo(SimulatorReply.Failed(HttpFailure.INSTANCE_MISMATCH))
      assertThat(
        client.status(old, id, intent, timeout),
      ).isEqualTo(SimulatorReply.Failed(HttpFailure.INSTANCE_MISMATCH))
      assertThat(client.status(instance, id, intent, timeout)).isEqualTo(SimulatorReply.Received(null))
      val first = client.submit(instance, id, intent, timeout)
      assertThat(first).isInstanceOf(SimulatorReply.Received::class.java)
      assertThat(client.submit(instance, id, intent, timeout)).isEqualTo(first)
      assertThat(client.status(instance, id, intent, timeout)).isEqualTo(first)
      assertThat(client.submit(instance, id, intent.copy(beneficiaryReference = "changed"), timeout))
        .isEqualTo(SimulatorReply.Failed(HttpFailure.INTENT_CONFLICT))
    }
  }

  private data class RequestInput(val body: String = "{}", val credential: String? = FIXTURE_CREDENTIAL)

  private fun raw(base: URI, method: String, path: String, instance: UUID, input: RequestInput = RequestInput()): Int {
    val request = HttpRequest.newBuilder(
      base.resolve(path),
    ).timeout(timeout).header(INSTANCE_HEADER, instance.toString())
    input.credential?.let { request.header("Authorization", "Bearer $it") }
    if (method ==
      "POST"
    ) {
      request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(input.body))
    }
    return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
  }
}
