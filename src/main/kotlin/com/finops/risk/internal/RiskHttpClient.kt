package com.finops.risk.internal

import com.fasterxml.jackson.core.JacksonException
import com.finops.risk.RiskEnvelope
import com.finops.risk.RiskRequest
import com.finops.risk.WIRE_VERSION
import com.finops.shared.BoundedHttpBody
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.springframework.http.HttpStatus

internal fun interface RiskDecisionClient {
  fun decide(request: RiskRequest): RiskEnvelope?
}

internal class RiskHttpClient(private val base: URI, private val credential: String, private val timeout: Duration) :
  RiskDecisionClient {
  init {
    val loopback = base.host in setOf("127.0.0.1", "localhost", "[::1]")
    require(
      (base.scheme == "https" || (base.scheme == "http" && loopback)) && base.host != null &&
        base.rawUserInfo == null && base.rawQuery == null && base.rawFragment == null && base.rawPath in setOf("", "/"),
    )
    require(timeout > Duration.ZERO && credential.isNotBlank() && credential.all { it in '!'..'~' })
  }

  private val http = HttpClient.newBuilder().connectTimeout(timeout).build()

  override fun decide(request: RiskRequest): RiskEnvelope? {
    val body = HttpRequest.BodyPublishers.ofByteArray(riskJson.writeValueAsBytes(request))
    val call = HttpRequest.newBuilder(base.resolve(RISK_PATH)).POST(body).timeout(timeout)
      .header("Content-Type", "application/json").header("Authorization", "Bearer $credential").build()
    val pending = http.sendAsync(call) { BoundedHttpBody(MAX_RISK_BODY) }
    return try {
      val response = pending.get(timeout.toNanos(), TimeUnit.NANOSECONDS)
      if (response.statusCode() == HttpStatus.OK.value() &&
        response.headers().allValues("Content-Type") == listOf("application/json")
      ) {
        riskJson.readValue(response.body(), RiskEnvelope::class.java).takeIf { it.matches(request) }
      } else {
        null
      }
    } catch (_: TimeoutException) {
      null
    } catch (_: ExecutionException) {
      null
    } catch (_: JacksonException) {
      null
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      null
    } finally {
      if (!pending.isDone) pending.cancel(true)
    }
  }

  private fun RiskEnvelope.matches(request: RiskRequest) =
    version == WIRE_VERSION && kind == request.kind && amountMinor == request.amountMinor &&
      currency == request.currency && fingerprint == request.fingerprint && issuedAtMs >= 0 &&
      expiresAtMs > issuedAtMs && tagPattern.matches(tag)
}
