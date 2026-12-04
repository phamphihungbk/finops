package com.finops.reconciliation.internal

import com.fasterxml.jackson.core.JacksonException
import com.finops.payment.ExportExecution
import com.finops.payment.ExportLimits
import com.finops.payment.ExportManifest
import com.finops.payment.ExportPage
import com.finops.payment.ExportUnavailable
import com.finops.payment.ExportWindow
import com.finops.payment.PaymentExportClient
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException

internal class Reconciliation(
  private val store: ReconciliationStore,
  private val limits: ExportLimits,
  private val provider: PaymentExportClient?,
) {
  fun start(instance: UUID, window: ExportWindow): UUID {
    val id = store.open(instance, window)
    resume(id)
    return id
  }

  fun resume(id: UUID): CaptureRun {
    while (true) {
      val run = store.read(id)
      when (run.stage) {
        "MANIFEST" -> manifest(run)
        "PAGES" -> importPage(run)
        "CAPTURE" -> store.freeze(id, limits.records)
        "KEYS" -> matchAndPublish(run)
        "COMPLETE" -> return run
        else -> error("Invalid reconciliation checkpoint")
      }
    }
  }

  fun replay(id: UUID): List<Observation> {
    val run = store.read(id)
    require(run.stage == "COMPLETE") { "Run is incomplete" }
    require(run.data.path("comparison_version").asInt() == 1) { "Unsupported comparison version" }
    return compare(run)
  }

  private fun manifest(run: CaptureRun) {
    if (Duration.between(run.window.lower, run.window.upper) > limits.window) {
      store.gap(run.id, "WINDOW", "WINDOW_LIMIT", stopPaging = true)
      return
    }
    attempt(run, "WINDOW", stopPaging = true) {
      val manifest = checkNotNull(provider).manifest(run.instance, run.window)
      validateManifest(run, manifest, limits)
      if (manifest.rowCount > limits.records) {
        store.gap(run.id, "WINDOW", "RECORD_LIMIT", stopPaging = true)
      } else {
        coverageGaps(run.window, manifest.covered).forEach {
          store.gap(run.id, "INTERVAL", "${it.start}/${it.end}")
        }
        store.saveManifest(run.id, manifest)
      }
    }
  }

  private fun importPage(run: CaptureRun) {
    attempt(run, "WINDOW", stopPaging = true) {
      val manifest = checkNotNull(run.manifest)
      val cursor = checkNotNull(run.cursor)
      val page = checkNotNull(provider).page(manifest, "cursor", cursor)
      validateWindowPage(run, manifest, cursor, page)
      store.savePage(run.id, "WINDOW", page)
    }
  }

  private fun matchAndPublish(run: CaptureRun) {
    val manifest = run.manifest
    val known = run.pages.flatMap { it.rows }.mapTo(mutableSetOf(), ExportExecution::requestId)
    val checked = run.pages.flatMapTo(mutableSetOf(), ExportPage::keys)
    val missing = run.internal.map(InternalExecution::request).filter { it !in known && it !in checked }
    if (manifest != null && missing.isNotEmpty() && !run.integrityFailure) {
      missing.chunked(limits.pageSize).forEach { keys -> importKeys(run.id, manifest, keys) }
    }
    val frozen = store.read(run.id)
    store.publish(run.id, compare(frozen))
  }

  private fun importKeys(id: UUID, manifest: ExportManifest, keys: List<UUID>) {
    val requested = keys.joinToString(",")
    val run = store.read(id)
    val failure = importFailure {
      val page = checkNotNull(provider).page(manifest, "keys", requested)
      require(
        page.instance == manifest.instance && page.snapshot == manifest.snapshot &&
          page.cursor == requested && page.keys == keys && page.next == null && page.rows.all { it.requestId in keys },
      )
      validateRows(run, page, limits)
      store.savePage(id, "KEYS", page)
    }
    if (failure != null) keys.forEach { store.gap(id, it.toString(), failure) }
  }

  private fun attempt(run: CaptureRun, scope: String, stopPaging: Boolean, action: () -> Unit) {
    val failure = importFailure(action)
    if (failure != null) store.gap(run.id, scope, failure, stopPaging)
  }
}

private fun coverageGaps(window: ExportWindow, covered: ExportWindow?): List<ExportWindow> {
  if (covered == null) return listOf(window)
  return buildList {
    if (window.lower < covered.lower) add(ExportWindow(window.start, covered.start))
    if (covered.upper < window.upper) add(ExportWindow(covered.end, window.end))
  }
}

private fun validateManifest(run: CaptureRun, manifest: ExportManifest, limits: ExportLimits) {
  require(
    manifest.instance == run.instance && manifest.window == run.window &&
      manifest.order > 0 && manifest.pageSize in 1..limits.pageSize && manifest.rowCount >= 0,
  )
  val start = Instant.parse(manifest.historyStart)
  val captured = Instant.parse(manifest.capturedAt)
  require(start <= captured)
  val expected = run.window
  manifest.covered?.let {
    require(it.lower < it.upper && it.lower >= maxOf(expected.lower, start))
    require(it.upper <= minOf(expected.upper, captured))
  }
}

private fun validateWindowPage(run: CaptureRun, manifest: ExportManifest, cursor: String, page: ExportPage) {
  require(page.instance == manifest.instance && page.snapshot == manifest.snapshot && page.cursor == cursor)
  require(page.keys.isEmpty())
  val offset = cursor.substringAfter(':').toInt()
  val end = offset + page.rows.size
  require(offset == run.pages.sumOf { it.rows.size } && end <= manifest.rowCount)
  require(page.rows.size == minOf(manifest.pageSize, manifest.rowCount - offset))
  require(page.next == if (end < manifest.rowCount) "${manifest.snapshot}:$end" else null)
  require(page.rows.all { manifest.covered?.contains(Instant.parse(it.firstExecution)) == true })
  val sorted = compareBy<ExportExecution>({ Instant.parse(it.firstExecution) }, { it.requestId }, { it.position })
  val previous = run.pages.flatMap { it.rows }.maxWithOrNull(sorted)
  val sequence = listOfNotNull(previous) + page.rows
  require(sequence.zipWithNext().all { (left, right) -> sorted.compare(left, right) < 0 })
  val limits = ExportLimits(pageSize = manifest.pageSize, records = maxOf(manifest.rowCount, manifest.pageSize))
  validateRows(run, page, limits)
}

private val currencyCode = Regex("[A-Z]{3}")

private fun validateRows(run: CaptureRun, page: ExportPage, limits: ExportLimits) {
  val rows = run.pages.flatMap { it.rows } + page.rows
  require(page.rows.size <= limits.pageSize && rows.map { it.position }.distinct().size <= limits.records)
  val capturedAt = Instant.parse(checkNotNull(run.manifest).capturedAt)
  require(
    page.rows.all {
      it.position > 0 && it.revision > 0 && it.amountMinor > 0 && it.beneficiary.isNotBlank() &&
        it.currency.matches(currencyCode) && !Instant.parse(it.firstExecution).isAfter(capturedAt)
    },
  )
  require(rows.groupBy { it.position }.values.all { it.distinct().size == 1 })
}

private fun importFailure(action: () -> Unit): String? = try {
  action()
  null
} catch (failure: InterruptedException) {
  Thread.currentThread().interrupt()
  throw failure
} catch (_: ExportUnavailable) {
  "SNAPSHOT_UNAVAILABLE"
} catch (_: TimeoutException) {
  "PROVIDER_UNAVAILABLE"
} catch (_: ExecutionException) {
  "PROVIDER_UNAVAILABLE"
} catch (_: JacksonException) {
  "INVALID_INPUT"
} catch (_: DateTimeException) {
  "INVALID_INPUT"
} catch (_: IllegalArgumentException) {
  "INVALID_INPUT"
} catch (_: IllegalStateException) {
  "INVALID_INPUT"
}
