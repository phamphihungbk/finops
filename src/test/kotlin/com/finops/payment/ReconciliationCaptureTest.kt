package com.finops.payment

import com.finops.reconciliation.internal.Discrepancy
import com.finops.reconciliation.internal.FindingState
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class ReconciliationCaptureTest : PaymentReconciliationFixture() {
  @Test
  fun `RC-08 an incomplete page sequence cannot establish absence`() {
    ReconciliationSimulator(base).use { simulator ->
      submit(simulator, 12)
      simulator.time(at(21))
      val captured = simulator.client(limits).manifest(simulator.instance, window)
      val id = store.open(simulator.instance, window)
      assertThat(store.saveManifest(id, captured.copy(rowCount = 2))).isTrue()
      val run = reconciler(simulator).resume(id)
      assertThat(run.gap("WINDOW")).isTrue()
      assertThat(run.windowVerified).isFalse()
      assertThat(run.pages).isEmpty()
    }
  }

  @Test
  fun `RC-10 RC-11 page and checkpoint commit together and exact retries have no effect`() {
    ReconciliationSimulator(base).use { simulator ->
      submit(simulator, 12)
      submit(simulator, 14)
      val (id, manifest) = staged(simulator)
      val head = page(manifest, simulator)
      tx.executeWithoutResult { status ->
        assertThat(store.savePage(id, "WINDOW", head)).isEqualTo("SAVED")
        status.setRollbackOnly()
      }
      assertThat(store.read(id).pages).isEmpty()
      assertThat(store.read(id).cursor).isEqualTo(head.cursor)
      assertThat(store.savePage(id, "WINDOW", head)).isEqualTo("SAVED")
      assertThat(store.savePage(id, "WINDOW", head)).isEqualTo("ALREADY_SAVED")
      assertThat(store.read(id).pages).containsExactly(head)
      assertThat(store.read(id).cursor).isEqualTo(head.next)
      val complete = reconciler(simulator).resume(id)
      assertThat(complete.pages.sumOf { it.rows.size }).isEqualTo(2)
      assertThat(complete.windowVerified).isTrue()
    }
  }

  @Test
  fun `RC-12 changed contents under a saved cursor invalidate coverage`() {
    ReconciliationSimulator(base).use { simulator ->
      submit(simulator, 12)
      submit(simulator, 14)
      val (id, manifest) = staged(simulator)
      val head = page(manifest, simulator)
      assertThat(store.savePage(id, "WINDOW", head)).isEqualTo("SAVED")
      val altered = head.copy(rows = head.rows.map { it.copy(amountMinor = 1) })
      assertThat(store.savePage(id, "WINDOW", altered)).isEqualTo("CHANGED_CONTENTS")
      val complete = reconciler(simulator).resume(id)
      assertThat(complete.integrityFailure).isTrue()
      assertThat(complete.pages).containsExactly(head)
      assertThat(complete.windowVerified).isFalse()
      assertThat(reconciler(null).replay(id)).isEmpty()
    }
  }

  @Test
  fun `RC-13 expiry after a committed prefix never resumes from a replacement snapshot`() {
    ReconciliationSimulator(base).use { simulator ->
      submit(simulator, 12)
      submit(simulator, 14)
      val (id, manifest) = staged(simulator)
      val head = page(manifest, simulator)
      assertThat(store.savePage(id, "WINDOW", head)).isEqualTo("SAVED")
      simulator.time(at(52))
      val complete = reconciler(simulator).resume(id)
      assertThat(complete.gap("WINDOW")).isTrue()
      assertThat(complete.manifest?.snapshot).isEqualTo(manifest.snapshot)
      assertThat(complete.pages).containsExactly(head)
      val fresh = store.read(reconciler(simulator).start(simulator.instance, window))
      assertThat(fresh.manifest?.snapshot).isNotEqualTo(manifest.snapshot)
    }
  }

  @Test
  fun `RC-14 loss after window pages leaves a gap for outstanding cross-window keys`() {
    ReconciliationSimulator(base).use { simulator ->
      val local = started(simulator).payment
      val (id, manifest) = staged(simulator)
      assertThat(store.savePage(id, "WINDOW", page(manifest, simulator))).isEqualTo("SAVED")
      assertThat(store.freeze(id, limits.records)).isTrue()
      simulator.time(at(60))
      val finished = reconciler(simulator).resume(id)
      assertThat(finished.windowVerified).isTrue()
      assertThat(finished.gap(local.providerRequestId.value.toString())).isTrue()
      val missing = reconciler(null).replay(id).single()
      assertThat(missing.kind).isEqualTo(Discrepancy.MISSING_PROVIDER)
      assertThat(missing.state).isEqualTo(FindingState.PROVISIONAL)
      assertFunds(local.sourceAccount, 10_000, 2_000)
    }
  }

  @Test
  fun `RC-15 RC-18 RC-19 RC-21 only fully covered submissions ending before capture confirm missing`() {
    ReconciliationSimulator(base).use { simulator ->
      val atStart = started(simulator, start = 10, ended = 11).payment
      val atEnd = started(simulator, start = 20, ended = 21).payment
      val exactlyCaptured = started(simulator, start = 11, ended = 25).payment
      val legacy = withEvidence(reserved(), ProviderOutcome.SUCCEEDED, simulator.instance)
      observer.update("delete from finops.payment_dispatch_timing where payment_id = ?", legacy.id.value)
      simulator.time(at(25))
      val id = reconciler(simulator).start(simulator.instance, window)
      val results = reconciler(null).replay(id).associate { it.request to it.state }
      assertThat(results).containsEntry(atStart.providerRequestId.value, FindingState.CONFIRMED)
        .containsEntry(exactlyCaptured.providerRequestId.value, FindingState.PROVISIONAL)
        .containsEntry(legacy.providerRequestId.value, FindingState.PROVISIONAL)
        .doesNotContainKey(atEnd.providerRequestId.value)
      assertThat(store.read(id).internal.single { it.request == legacy.providerRequestId.value }.startedAt).isNull()
      assertFunds(atStart.sourceAccount, 10_000, 2_000)
    }
  }
}
