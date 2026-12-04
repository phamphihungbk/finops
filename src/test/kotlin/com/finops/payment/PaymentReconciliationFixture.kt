package com.finops.payment

import com.finops.payment.internal.provider.SimulatorReply
import com.finops.payment.internal.provider.SubmissionPin
import com.finops.payment.internal.provider.SubmissionStore
import com.finops.reconciliation.internal.Reconciliation
import com.finops.reconciliation.internal.ReconciliationStore
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest(properties = ["test.phase61=true", "finops.payment.settlement.enabled=true"])
internal abstract class PaymentReconciliationFixture : SettlementFixture() {
  @Autowired protected lateinit var submissions: SubmissionStore

  protected val store by lazy { ReconciliationStore(jdbc) }
  protected val base: Instant = Instant.parse("2026-03-01T00:00:00Z")
  protected val window: ExportWindow get() = window(10, 20)
  protected val limits = ExportLimits(pageSize = 1, records = 20)

  protected fun window(start: Long, end: Long) = ExportWindow(at(start).toString(), at(end).toString())

  protected fun at(second: Long): Instant = base.plusSeconds(second)

  protected fun offset(second: Long): OffsetDateTime = at(second).atOffset(ZoneOffset.UTC)

  protected fun reconciler(simulator: ReconciliationSimulator?, config: ExportLimits = limits) =
    Reconciliation(store, config, simulator?.client(config))

  protected fun started(
    simulator: ReconciliationSimulator,
    start: Long = 12,
    ended: Long = 13,
    payment: PaymentIntent = reserved(),
  ): SubmissionPin {
    val pin = SubmissionPin(payment, simulator.instance)
    check(submissions.start(pin, payment.version, budget, Duration.ofSeconds(30)) == "STARTED")
    check(submissions.closeDispatch(pin, budget))
    observer.update(
      "update finops.payment_dispatch_timing set started_at = ?, closed_at = ?, deadline = ? where payment_id = ?",
      offset(start),
      offset(ended),
      offset(ended + 8),
      payment.id.value,
    )
    return pin
  }

  protected fun submit(simulator: ReconciliationSimulator, second: Long, payment: PaymentIntent = reserved()) {
    simulator.time(at(second))
    assertThat(simulator.http.submit(simulator.instance, payment.providerRequestId, payment.intent, budget))
      .isInstanceOf(SimulatorReply.Received::class.java)
  }

  protected fun staged(simulator: ReconciliationSimulator): Pair<UUID, ExportManifest> {
    simulator.time(at(21))
    val id = store.open(simulator.instance, window)
    val manifest = simulator.client(limits).manifest(simulator.instance, window)
    check(store.saveManifest(id, manifest) == true)
    return id to manifest
  }

  protected fun page(manifest: ExportManifest, simulator: ReconciliationSimulator, offset: Int = 0) =
    simulator.client(limits).page(manifest, "cursor", "${manifest.snapshot}:$offset")
}
