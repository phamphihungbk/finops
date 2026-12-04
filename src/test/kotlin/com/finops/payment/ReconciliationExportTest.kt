package com.finops.payment

import com.finops.reconciliation.internal.Discrepancy
import com.finops.reconciliation.internal.FindingState
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test

internal class ReconciliationExportTest : PaymentReconciliationFixture() {
  @Test
  fun `RC-01 export uses an isolated credential and leaves live state alone`() {
    ReconciliationSimulator(base).use { simulator ->
      val payment = reserved()
      submit(simulator, 12, payment)
      simulator.time(at(25))
      val manifest = simulator.client(limits).manifest(simulator.instance, window)
      assertThat(page(manifest, simulator).rows).hasSize(1)
      for (verb in listOf("GET", "POST")) {
        assertThat(request(simulator, "/v1/operations/${payment.providerRequestId.value}", RECON_EXPORT_TOKEN, verb))
          .isEqualTo(401)
      }
      val path = "/v1/operations/${payment.providerRequestId.value}/reversal"
      assertThat(request(simulator, path, RECON_EXPORT_TOKEN)).isEqualTo(401)
      assertThat(request(simulator, "/v1/execution-snapshots", FIXTURE_CREDENTIAL)).isEqualTo(401)
      assertThat(request(simulator, "/v1/execution-snapshots", null)).isEqualTo(401)
      assertThat(simulator.http.status(simulator.instance, payment.providerRequestId, payment.intent, budget))
        .isNotNull()
    }
  }

  @Test
  fun `RC-02 RC-03 RC-15 RC-16 revisions and new executions preserve frozen pages and boundary times`() {
    ReconciliationSimulator(base).use { simulator ->
      val payment = reserved()
      submit(simulator, 10, payment)
      submit(simulator, 15)
      submit(simulator, 20)
      simulator.time(at(21))
      val first = simulator.client(limits).manifest(simulator.instance, window)
      val head = page(first, simulator)
      assertThat(first.rowCount).isEqualTo(2)
      simulator.advance(payment.providerRequestId, ProviderOutcome.SUCCEEDED)
      submit(simulator, 22)
      val newer = simulator.client(limits).manifest(simulator.instance, window)
      assertThat(page(first, simulator)).isEqualTo(head)
      assertThat(head.rows.single().firstExecution).isEqualTo(at(10).toString())
      assertThat(page(newer, simulator).rows.single().outcome).isEqualTo(ProviderOutcome.SUCCEEDED)
      assertThat(page(newer, simulator).rows.single().firstExecution).isEqualTo(at(10).toString())
      assertThat(page(first, simulator, 1).next).isNull()
      assertThat(catchThrowable { simulator.client(limits).page(newer, "cursor", head.cursor) })
        .isInstanceOf(ExportUnavailable::class.java)
    }
  }

  @Test
  fun `RC-04 RC-06 RC-07 absent instance partial coverage and verified empty window are distinct`() {
    ReconciliationSimulator(base).use { simulator ->
      simulator.time(at(25))
      val finished = store.read(reconciler(simulator).start(simulator.instance, window))
      assertThat(finished.windowVerified).isTrue()
      assertThat(finished.pages.single().rows).isEmpty()
      val partial = store.read(reconciler(simulator).start(simulator.instance, window(20, 30)))
      assertThat(partial.gap("INTERVAL")).isTrue()
      val missing = store.read(reconciler(simulator).start(UUID.randomUUID(), window))
      assertThat(missing.gap("WINDOW")).isTrue()
      assertThat(missing.manifest).isNull()
    }
  }

  @Test
  fun `RC-05 at capacity new snapshots fail and expiry frees the existing slot`() {
    ReconciliationSimulator(base, capacity = 1).use { simulator ->
      simulator.time(at(21))
      val first = simulator.client(limits).manifest(simulator.instance, window)
      assertThat(catchThrowable { simulator.client(limits).manifest(simulator.instance, window) })
        .isInstanceOfSatisfying(ExportUnavailable::class.java) { assertThat(it.status).isEqualTo(429) }
      assertThat(page(first, simulator).rows).isEmpty()
      simulator.time(at(52))
      assertThat(catchThrowable { page(first, simulator) })
        .isInstanceOfSatisfying(ExportUnavailable::class.java) { assertThat(it.status).isEqualTo(404) }
      assertThat(simulator.client(limits).manifest(simulator.instance, window).snapshot).isNotEqualTo(first.snapshot)
    }
  }

  @Test
  fun `RC-09 fixed bounds produce gaps rather than truncating captured input`() {
    ReconciliationSimulator(base).use { simulator ->
      submit(simulator, 12)
      submit(simulator, 13)
      simulator.time(at(25))
      val limited = reconciler(simulator, limits.copy(records = 1))
      assertThat(store.read(limited.start(simulator.instance, window)).gap("WINDOW")).isTrue()
      val timed = reconciler(simulator, limits.copy(timeout = Duration.ofNanos(1)))
      assertThat(store.read(timed.start(simulator.instance, window)).gap("WINDOW")).isTrue()
      val short = reconciler(simulator, limits.copy(window = Duration.ofSeconds(1)))
      assertThat(store.read(short.start(simulator.instance, window)).gap("WINDOW")).isTrue()
      val oversized = reconciler(simulator, ExportLimits(pageSize = 101, records = 101))
      assertThat(store.read(oversized.start(simulator.instance, window)).gap("WINDOW")).isTrue()
    }
  }

  @Test
  fun `RC-17 RC-20 RC-22 RC-23 RC-24 cross-window peers and exact replay survive changing sources`() {
    val processor: com.finops.reconciliation.internal.Reconciliation
    val id: UUID
    ReconciliationSimulator(base).use { simulator ->
      val local = started(simulator).payment
      submit(simulator, 21, local)
      val orphan = reserved()
      submit(simulator, 16, orphan)
      simulator.time(at(23))
      processor = reconciler(simulator)
      id = processor.start(simulator.instance, window)
      val observations = processor.replay(id)
      assertThat(observations).anySatisfy {
        assertThat(it.request).isEqualTo(orphan.providerRequestId.value)
        assertThat(it.kind).isEqualTo(Discrepancy.MISSING_INTERNAL)
        assertThat(it.state).isEqualTo(FindingState.CONFIRMED)
      }
      assertThat(observations.filter { it.request == local.providerRequestId.value && it.state != FindingState.CLEAR })
        .isEmpty()
      assertThat(store.read(id).pages.flatMap { it.keys }).contains(local.providerRequestId.value)
      started(simulator, payment = orphan)
      val fresh = processor.start(simulator.instance, window)
      val freshMissing = processor.replay(fresh).filter {
        it.kind == Discrepancy.MISSING_INTERNAL && it.state != FindingState.CLEAR
      }
      assertThat(freshMissing).isEmpty()
      assertThat(processor.replay(id)).isEqualTo(observations)
    }
    assertThat(reconciler(null).replay(id)).isEqualTo(processor.replay(id))
  }

  private fun request(simulator: ReconciliationSimulator, path: String, token: String?, verb: String = "GET"): Int {
    val builder = HttpRequest.newBuilder(simulator.url.resolve(path)).method(verb, HttpRequest.BodyPublishers.noBody())
    token?.let { builder.header("Authorization", "Bearer $it") }
    return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
  }
}
