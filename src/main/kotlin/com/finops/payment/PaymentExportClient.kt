package com.finops.payment

import com.finops.payment.internal.provider.BoundedProviderBody
import com.finops.payment.internal.provider.EXPORT_PATH
import com.finops.payment.internal.provider.INSTANCE_HEADER
import com.finops.payment.internal.provider.ProviderSettings
import com.finops.payment.internal.provider.SimulatorHttpClient
import com.finops.payment.internal.provider.SimulatorReply
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.springframework.http.HttpStatus

private const val ROW_BYTES_LIMIT = 8192
private const val MANIFEST_BYTES_LIMIT = 16384

internal class PaymentExportClient(
  private val base: URI,
  private val credential: String,
  private val limits: ExportLimits,
) {
  private val client = HttpClient.newBuilder().connectTimeout(limits.timeout).build()

  init {
    ProviderSettings(base)
    require(credential.isNotBlank())
  }

  fun manifest(instance: UUID, window: ExportWindow): ExportManifest = fetch(
    instance,
    "$EXPORT_PATH?start=${window.start}&end=${window.end}&size=${limits.pageSize}",
    ExportManifest::class.java,
    MANIFEST_BYTES_LIMIT,
  )

  fun page(manifest: ExportManifest, query: String, request: String): ExportPage = fetch(
    manifest.instance,
    "$EXPORT_PATH/${manifest.snapshot}/pages?$query=$request",
    ExportPage::class.java,
    Math.multiplyExact(limits.pageSize, ROW_BYTES_LIMIT),
  )

  private fun <T> fetch(instance: UUID, path: String, type: Class<T>, maxBytes: Int): T {
    val request = HttpRequest.newBuilder(base.resolve(path)).header("Authorization", "Bearer $credential")
      .header(INSTANCE_HEADER, instance.toString()).timeout(limits.timeout).GET().build()
    val pending = client.sendAsync(request) { BoundedProviderBody(maxBytes) }
    val response = try {
      pending.get(limits.timeout.toNanos(), TimeUnit.NANOSECONDS)
    } finally {
      if (!pending.isDone) pending.cancel(true)
    }
    if (response.statusCode() != HttpStatus.OK.value()) throw ExportUnavailable(response.statusCode())
    require(response.headers().allValues("Content-Type") == listOf("application/json"))
    return paymentExportJson.readValue(response.body(), type)
  }
}

internal class ExportUnavailable(val status: Int) : RuntimeException("Simulator export unavailable")

internal class PaymentStatusProbe(base: URI, credential: String, private val timeout: Duration) {
  private val client = SimulatorHttpClient(ProviderSettings(base), credential)

  fun status(pin: UUID, request: ProviderRequestId, intent: ProviderIntent): VerifiedProviderStatus? = receive(
    client.status(pin, request, intent, timeout).let { reply ->
      when (reply) {
        is SimulatorReply.Received -> SimulatorReply.Received(VerifiedProviderStatus(reply.value), reply.interrupted)
        is SimulatorReply.Failed -> reply
      }
    },
  )

  private fun <T> receive(reply: SimulatorReply<T>): T? = when (reply) {
    is SimulatorReply.Received -> reply.value.also { if (reply.interrupted) Thread.currentThread().interrupt() }
    is SimulatorReply.Failed -> {
      if (reply.interrupted) Thread.currentThread().interrupt()
      null
    }
  }
}

internal data class VerifiedProviderStatus(val evidence: PaymentObservation.Snapshot?)
