package com.finops.payment.internal.provider

import com.finops.payment.ExportExecution
import com.finops.payment.ExportLimits
import com.finops.payment.ExportManifest
import com.finops.payment.ExportPage
import com.finops.payment.ExportWindow
import com.finops.payment.internal.SimulatedPaymentProvider
import com.finops.payment.paymentExportJson
import com.sun.net.httpserver.HttpExchange
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus

internal const val SNAPSHOT_CAPACITY = 4
internal const val SNAPSHOT_MINUTES = 5L
internal const val EXPORT_PATH = "/v1/execution-snapshots"

internal class SimulatorExports(
  private val credential: String,
  private val provider: SimulatedPaymentProvider,
  private val limits: ExportLimits = ExportLimits(),
  private val ttl: Duration = Duration.ofMinutes(SNAPSHOT_MINUTES),
  private val capacity: Int = SNAPSHOT_CAPACITY,
  private val clock: Clock = Clock.systemUTC(),
) {
  private val snapshots = mutableMapOf<UUID, Frozen>()
  private var order = 0L

  init {
    require(credential.isNotBlank() && ttl > Duration.ZERO && capacity > 0)
  }

  fun distinctFrom(live: String) = require(live != credential) { "Export and live credentials must be distinct" }

  fun handle(exchange: HttpExchange, instance: UUID) {
    val supplied = exchange.requestHeaders["Authorization"]?.singleOrNull().orEmpty()
    val reply = when {
      !MessageDigest.isEqual(
        supplied.toByteArray(),
        "Bearer $credential".toByteArray(),
      ) -> ExportReply(HttpStatus.UNAUTHORIZED)
      exchange.requestMethod != "GET" -> ExportReply(HttpStatus.METHOD_NOT_ALLOWED)
      exchange.requestHeaders[INSTANCE_HEADER]?.singleOrNull() != instance.toString() -> ExportReply(
        HttpStatus.PRECONDITION_FAILED,
      )
      else -> serve(exchange, instance)
    }
    val bytes = paymentExportJson.writeValueAsBytes(reply.body ?: mapOf("status" to reply.status.value()))
    exchange.responseHeaders.set("Content-Type", "application/json")
    exchange.sendResponseHeaders(reply.status.value(), bytes.size.toLong())
    exchange.responseBody.write(bytes)
  }

  @Synchronized
  private fun serve(exchange: HttpExchange, instance: UUID): ExportReply {
    val now = clock.instant()
    snapshots.values.removeIf { it.expires <= now }
    val path = exchange.requestURI.path.removePrefix(EXPORT_PATH)
    val query = exchange.requestURI.rawQuery.orEmpty().split('&').filter(String::isNotEmpty).associate {
      require(it.contains('='))
      it.substringBefore('=') to it.substringAfter('=')
    }
    return if (path.isEmpty()) {
      capture(instance, query, now)
    } else {
      val id = UUID.fromString(path.removePrefix("/").removeSuffix("/pages"))
      require(path == "/$id/pages")
      snapshots[id]?.let { ExportReply(HttpStatus.OK, it.page(query, limits.pageSize)) }
        ?: ExportReply(HttpStatus.NOT_FOUND)
    }
  }

  private fun capture(instance: UUID, query: Map<String, String>, now: Instant): ExportReply {
    val start = Instant.parse(requireNotNull(query["start"]))
    val end = Instant.parse(requireNotNull(query["end"]))
    require(start < end && Duration.between(start, end) <= limits.window)
    val pageSize = requireNotNull(query["size"]).toInt()
    require(pageSize in 1..limits.pageSize)
    if (snapshots.size >= capacity) return ExportReply(HttpStatus.TOO_MANY_REQUESTS)
    val input = provider.capture(limits.records)
    val request = ExportWindow(start.toString(), end.toString())
    val lower = maxOf(start, input.historyStart)
    val upper = minOf(end, input.capturedAt)
    val coverage = if (lower < upper) ExportWindow(lower.toString(), upper.toString()) else null
    val rows = input.rows.sortedWith(compareBy({ Instant.parse(it.firstExecution) }, ExportExecution::requestId))
    val matching = rows.filter { coverage?.contains(Instant.parse(it.firstExecution)) == true }
    val manifest = ExportManifest(
      instance, UUID.randomUUID(), ++order, input.capturedAt.toString(), request,
      input.historyStart.toString(), coverage, matching.size, pageSize,
    )
    snapshots[manifest.snapshot] = Frozen(manifest, matching, rows.groupBy(ExportExecution::requestId), now.plus(ttl))
    return ExportReply(HttpStatus.OK, manifest)
  }

  private data class ExportReply(val status: HttpStatus, val body: Any? = null)

  private data class Frozen(
    val manifest: ExportManifest,
    val window: List<ExportExecution>,
    val byKey: Map<UUID, List<ExportExecution>>,
    val expires: Instant,
  ) {
    fun page(query: Map<String, String>, limit: Int): ExportPage {
      val keys = query["keys"]
      if (keys != null) {
        val requested = keys.split(',').map(UUID::fromString)
        require(requested.size in 1..limit && requested.distinct().size == requested.size && "cursor" !in query)
        val rows = requested.flatMap { byKey[it].orEmpty() }
        return ExportPage(manifest.instance, manifest.snapshot, keys, null, requested, rows)
      }
      val cursor = requireNotNull(query["cursor"])
      require(cursor.substringBefore(':') == manifest.snapshot.toString())
      val offset = cursor.substringAfter(':').toInt()
      require(offset in 0..window.size && offset % manifest.pageSize == 0)
      val end = minOf(window.size, offset + manifest.pageSize)
      val next = if (end < window.size) "${manifest.snapshot}:$end" else null
      return ExportPage(manifest.instance, manifest.snapshot, cursor, next, emptyList(), window.subList(offset, end))
    }
  }
}
