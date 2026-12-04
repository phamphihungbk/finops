package com.finops.reconciliation.internal

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.treeToValue
import com.finops.payment.ExportManifest
import com.finops.payment.ExportPage
import com.finops.payment.ExportWindow
import com.finops.payment.ProviderOutcome
import com.finops.payment.paymentExportJson
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate

internal data class InternalExecution(
  val request: UUID,
  val beneficiary: String,
  val amountMinor: Long,
  val currency: String,
  val outcome: ProviderOutcome?,
  val revision: Long?,
  val applied: Boolean,
  val startedAt: Instant?,
  val endedAt: Instant?,
)

internal data class CaptureRun(val id: UUID, val data: JsonNode) {
  val stage: String get() = data.path("stage").asText()
  val instance: UUID get() = UUID.fromString(data.path("instance").asText())
  val cursor: String? get() = data.optionalText("cursor")
  val manifest: ExportManifest?
    get() = data.get("manifest")?.takeUnless(JsonNode::isNull)?.let(paymentExportJson::treeToValue)
  val window: ExportWindow get() = ExportWindow(
    Instant.parse(data.path("window_start").asText()).toString(),
    Instant.parse(data.path("window_end").asText()).toString(),
  )
  val pages: List<ExportPage> get() = data.path("pages").map { paymentExportJson.treeToValue(it.path("body")) }
  val internal: List<InternalExecution> get() = data.path("internal_capture").map {
    InternalExecution(
      UUID.fromString(it.path("request_id").asText()), it.path("beneficiary").asText(),
      it.path("amount_minor").asLong(), it.path("currency").asText(),
      it.optionalText("outcome")?.let(ProviderOutcome::valueOf),
      it.get("revision")?.takeUnless(JsonNode::isNull)?.asLong(),
      it.path("applied").asBoolean(), it.optionalText("started_at")?.let(Instant::parse),
      it.optionalText("ended_at")?.let(Instant::parse),
    )
  }

  val windowVerified: Boolean get() = manifest != null && cursor == null && !gap("WINDOW")
  val integrityFailure: Boolean get() = data.path("gaps").any { it.path("detail").asText() == "SNAPSHOT_INTEGRITY" }

  fun gap(scope: String): Boolean = data.path("gaps").any { it.path("scope").asText() == scope }
}

private fun JsonNode.optionalText(field: String): String? = get(field)?.takeUnless(JsonNode::isNull)?.asText()

internal class ReconciliationStore(private val jdbc: JdbcTemplate) {
  fun open(instance: UUID, window: ExportWindow): UUID = checkNotNull(
    jdbc.queryForObject(
      "select finops_reconciliation.open_run(?, ?, ?)",
      UUID::class.java,
      instance,
      OffsetDateTime.parse(window.start),
      OffsetDateTime.parse(window.end),
    ),
  )

  fun read(id: UUID): CaptureRun {
    val data = jdbc.queryForObject("select finops_reconciliation.read_run(?)::text", String::class.java, id)
    return CaptureRun(id, paymentExportJson.readTree(checkNotNull(data) { "Run is unavailable" }))
  }

  fun saveManifest(id: UUID, manifest: ExportManifest) = jdbc.queryForObject(
    "select finops_reconciliation.save_manifest(?, ?::jsonb)",
    Boolean::class.java,
    id,
    paymentExportJson.writeValueAsString(manifest),
  )

  fun savePage(id: UUID, kind: String, page: ExportPage) = jdbc.queryForObject(
    "select finops_reconciliation.save_page(?, ?, ?, ?::jsonb)",
    String::class.java,
    id,
    kind,
    page.cursor,
    paymentExportJson.writeValueAsString(page),
  )

  fun gap(id: UUID, scope: String, reason: String, stopPaging: Boolean = false) = jdbc.queryForObject(
    "select finops_reconciliation.record_gap(?, ?, ?, ?)",
    Boolean::class.java,
    id,
    scope,
    reason,
    stopPaging,
  )

  fun freeze(id: UUID, limit: Int) = jdbc.queryForObject(
    "select finops_reconciliation.freeze_internal(?, ?)",
    Boolean::class.java,
    id,
    limit,
  )

  fun publish(id: UUID, results: List<Observation>) = jdbc.queryForObject(
    "select finops_reconciliation.publish(?, ?::jsonb)",
    Boolean::class.java,
    id,
    paymentExportJson.writeValueAsString(results),
  )
}
