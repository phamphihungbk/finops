package com.finops.payment

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.time.Duration
import java.time.Instant
import java.util.UUID

internal data class ExportWindow(val start: String, val end: String) {
  @get:JsonIgnore
  val lower: Instant get() = Instant.parse(start)

  @get:JsonIgnore
  val upper: Instant get() = Instant.parse(end)

  fun contains(time: Instant) = time >= lower && time < upper
}

internal data class ExportExecution(
  val position: Long,
  val requestId: UUID,
  val firstExecution: String,
  val beneficiary: String,
  val amountMinor: Long,
  val currency: String,
  val outcome: ProviderOutcome,
  val revision: Long,
)

internal data class ExportManifest(
  val instance: UUID,
  val snapshot: UUID,
  val order: Long,
  val capturedAt: String,
  val window: ExportWindow,
  val historyStart: String,
  val covered: ExportWindow?,
  val rowCount: Int,
  val pageSize: Int,
)

internal data class ExportPage(
  val instance: UUID,
  val snapshot: UUID,
  val cursor: String,
  val next: String?,
  val keys: List<UUID>,
  val rows: List<ExportExecution>,
)

private const val PAGE_SIZE = 100
private const val RECORD_LIMIT = 5000
private const val WINDOW_HOURS = 24L
private const val REQUEST_SECONDS = 3L

internal data class ExportLimits(
  val window: Duration = Duration.ofHours(WINDOW_HOURS),
  val pageSize: Int = PAGE_SIZE,
  val records: Int = RECORD_LIMIT,
  val timeout: Duration = Duration.ofSeconds(REQUEST_SECONDS),
) {
  init {
    require(window > Duration.ZERO && pageSize > 0 && records >= pageSize && timeout > Duration.ZERO)
  }
}

internal val paymentExportJson = jacksonObjectMapper()
  .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
  .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)

internal fun exportLimitsFrom(env: Map<String, String>): ExportLimits {
  val defaults = ExportLimits()
  return ExportLimits(
    env["FINOPS_RECONCILIATION_WINDOW"]?.let(Duration::parse) ?: defaults.window,
    env["FINOPS_RECONCILIATION_PAGE_SIZE"]?.toInt() ?: defaults.pageSize,
    env["FINOPS_RECONCILIATION_MAX_RECORDS"]?.toInt() ?: defaults.records,
    env["FINOPS_RECONCILIATION_TIMEOUT"]?.let(Duration::parse) ?: defaults.timeout,
  )
}
