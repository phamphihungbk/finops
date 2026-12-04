package com.finops.reconciliation.internal

import com.finops.payment.ExportExecution
import com.finops.payment.ProviderOutcome
import java.time.Instant
import java.util.UUID

internal enum class Discrepancy {
  MISSING_PROVIDER,
  MISSING_INTERNAL,
  DUPLICATE,
  AMOUNT,
  CURRENCY,
  BENEFICIARY,
  APPLY_PENDING,
  EVIDENCE_LAG,
  CAPTURE_TIMING,
  EVIDENCE_CONFLICT,
}

internal enum class FindingState { PROVISIONAL, CONFIRMED, CLEAR }

internal data class Observation(val request: UUID, val kind: Discrepancy, val state: FindingState)

internal fun compare(run: CaptureRun): List<Observation> {
  val provider = run.pages.flatMap { it.rows }.distinctBy { it.position }.groupBy(ExportExecution::requestId)
  val internal = run.internal.associateBy { it.request }
  val checked = run.pages.flatMapTo(mutableSetOf()) { it.keys }
  return (provider.keys + internal.keys).sorted().flatMap { key ->
    val rows = provider[key].orEmpty()
    val payment = internal[key]
    when {
      run.integrityFailure -> emptyList()
      rows.size > 1 -> listOf(Observation(key, Discrepancy.DUPLICATE, FindingState.CONFIRMED))
      rows.isEmpty() -> listOf(missingProvider(run, key, checkNotNull(payment), key in checked))
      payment == null -> {
        val state = if (run.gap("INTERNAL")) FindingState.PROVISIONAL else FindingState.CONFIRMED
        listOf(Observation(key, Discrepancy.MISSING_INTERNAL, state))
      }
      else -> {
        val observations = comparePair(key, rows.single(), payment)
        val complete = run.windowVerified && run.manifest?.covered == run.window &&
          !run.gap("INTERNAL") && !run.gap(key.toString())
        if (complete) observations else observations.filterNot { it.state == FindingState.CLEAR }
      }
    }
  }
}

private fun missingProvider(run: CaptureRun, key: UUID, payment: InternalExecution, checked: Boolean): Observation {
  val manifest = run.manifest
  val covered = manifest != null && run.windowVerified && checked && !run.gap(key.toString()) &&
    payment.startedAt != null && payment.startedAt >= Instant.parse(manifest.historyStart) &&
    payment.endedAt != null && payment.endedAt < Instant.parse(manifest.capturedAt)
  val state = if (covered) FindingState.CONFIRMED else FindingState.PROVISIONAL
  return Observation(key, Discrepancy.MISSING_PROVIDER, state)
}

private fun comparePair(key: UUID, row: ExportExecution, local: InternalExecution): List<Observation> {
  val mismatches = buildSet {
    if (row.amountMinor != local.amountMinor) add(Discrepancy.AMOUNT)
    if (row.currency != local.currency) add(Discrepancy.CURRENCY)
    if (row.beneficiary != local.beneficiary) add(Discrepancy.BENEFICIARY)
  }
  val comparable = if (mismatches.isEmpty()) Discrepancy.entries else intentAndPresence
  val observed = if (mismatches.isEmpty()) setOfNotNull(statusDifference(row, local)) else mismatches
  return comparable.map { kind ->
    Observation(key, kind, if (kind in observed) FindingState.CONFIRMED else FindingState.CLEAR)
  }
}

private val intentAndPresence = listOf(
  Discrepancy.MISSING_PROVIDER,
  Discrepancy.MISSING_INTERNAL,
  Discrepancy.DUPLICATE,
  Discrepancy.AMOUNT,
  Discrepancy.CURRENCY,
  Discrepancy.BENEFICIARY,
)

private fun statusDifference(row: ExportExecution, local: InternalExecution): Discrepancy? {
  val bothTerminal = row.outcome != ProviderOutcome.PENDING && local.outcome != ProviderOutcome.PENDING
  val revision = local.revision
  return when {
    revision == null -> Discrepancy.EVIDENCE_LAG.takeIf { row.outcome != ProviderOutcome.PENDING }
    row.outcome == local.outcome && row.revision == revision ->
      Discrepancy.APPLY_PENDING.takeIf { bothTerminal && !local.applied }
    row.revision == revision || bothTerminal -> Discrepancy.EVIDENCE_CONFLICT
    row.revision > revision && local.outcome == ProviderOutcome.PENDING -> Discrepancy.EVIDENCE_LAG
    row.revision < revision && row.outcome == ProviderOutcome.PENDING -> Discrepancy.CAPTURE_TIMING
    else -> Discrepancy.EVIDENCE_CONFLICT
  }
}
