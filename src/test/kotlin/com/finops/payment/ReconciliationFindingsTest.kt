package com.finops.payment

import com.finops.reconciliation.internal.Discrepancy
import com.finops.reconciliation.internal.FindingState
import com.finops.reconciliation.internal.Observation
import com.finops.reconciliation.internal.compare
import com.finops.shared.Currency
import com.finops.shared.Money
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class ReconciliationFindingsTest : PaymentReconciliationFixture() {
  @Test
  fun `RC-25 duplicated frozen source positions are reported without picking a row`() {
    ReconciliationSimulator(base).use { simulator ->
      val local = started(simulator).payment
      submit(simulator, 12, local)
      val (id, manifest) = staged(simulator)
      val first = page(manifest, simulator)
      val duplicate = first.rows.single().copy(position = 2L, amountMinor = 1)
      assertThat(store.savePage(id, "WINDOW", first.copy(rows = first.rows + duplicate))).isEqualTo("SAVED")
      reconciler(simulator).resume(id)
      assertThat(reconciler(null).replay(id)).containsExactly(
        Observation(local.providerRequestId.value, Discrepancy.DUPLICATE, FindingState.CONFIRMED),
      )
    }
  }

  @Test
  fun `RC-26 exact amount currency and beneficiary discrepancies are independent`() {
    ReconciliationSimulator(base).use { simulator ->
      val pin = started(simulator)
      simulator.time(at(12))
      val altered = ProviderIntent("different beneficiary", Money.of("425", Currency.JPY))
      simulator.http.submit(simulator.instance, pin.payment.providerRequestId, altered, budget)
      simulator.time(at(25))
      val before = financial.capture()
      val id = reconciler(simulator).start(simulator.instance, window)
      assertThat(activeFindings(id)).containsExactlyInAnyOrder(
        Discrepancy.AMOUNT,
        Discrepancy.CURRENCY,
        Discrepancy.BENEFICIARY,
      )
      assertThat(financial.capture()).isEqualTo(before)
    }
  }

  @Test
  fun `RC-27 RC-28 RC-29 RC-30 application and revision differences are classified independently`() {
    ReconciliationSimulator(base).use { simulator ->
      val lag = started(simulator)
      val waiting = started(simulator)
      val early = started(simulator)
      val conflict = started(simulator)
      val pins = listOf(lag, waiting, early, conflict)
      pins.forEach { submit(simulator, 12, it.payment) }
      for (pin in listOf(lag, waiting, conflict)) {
        simulator.advance(pin.payment.providerRequestId, ProviderOutcome.SUCCEEDED)
      }
      record(waiting, ProviderOutcome.SUCCEEDED)
      record(early, ProviderOutcome.SUCCEEDED)
      record(conflict, ProviderOutcome.REJECTED)
      simulator.time(at(25))
      val snapshot = financial.capture()
      val id = reconciler(simulator).start(simulator.instance, window)
      val results = reconciler(null).replay(id).filter { it.state == FindingState.CONFIRMED }
      assertThat(results.associate { it.request to it.kind }).containsExactlyInAnyOrderEntriesOf(
        mapOf(
          lag.payment.providerRequestId.value to Discrepancy.EVIDENCE_LAG,
          waiting.payment.providerRequestId.value to Discrepancy.APPLY_PENDING,
          early.payment.providerRequestId.value to Discrepancy.CAPTURE_TIMING,
          conflict.payment.providerRequestId.value to Discrepancy.EVIDENCE_CONFLICT,
        ),
      )
      assertThat(financial.capture()).isEqualTo(snapshot)
      for (pin in pins) assertFunds(pin.payment.sourceAccount, 10_000, 2_000)
    }
  }

  @Test
  fun `RC-31 RC-32 RC-34 overlap replay and incomplete coverage preserve monotone finding history`() {
    ReconciliationSimulator(base).use { simulator ->
      val local = started(simulator).payment
      simulator.time(at(25))
      val first = reconciler(simulator).start(simulator.instance, window)
      val overlap = reconciler(simulator).start(simulator.instance, window(11, 21))
      assertThat(activeFindings(first)).containsExactly(Discrepancy.MISSING_PROVIDER)
      assertThat(activeFindings(overlap)).containsExactly(Discrepancy.MISSING_PROVIDER)
      assertThat(transitions(local)).containsExactly("CONFIRMED")
      val gap = reconciler(null).start(simulator.instance, window)
      assertThat(activeFindings(gap)).isEmpty()
      assertThat(transitions(local)).containsExactly("CONFIRMED")
      submit(simulator, 26, local)
      simulator.time(at(27))
      reconciler(simulator).start(simulator.instance, window)
      assertThat(transitions(local)).containsExactly("CONFIRMED", "CLEAR")
      reconciler(null).replay(first)
      assertThat(transitions(local)).containsExactly("CONFIRMED", "CLEAR")
    }
  }

  @Test
  fun `RC-33 older and incomparable captures cannot reopen newer cleared findings`() {
    ReconciliationSimulator(base).use { simulator ->
      val local = started(simulator).payment
      simulator.time(at(25))
      reconciler(simulator).start(simulator.instance, window)
      val delayed = ready(simulator)
      val providerOlder = simulator.client(limits).manifest(simulator.instance, window)
      submit(simulator, 26, local)
      simulator.time(at(27))
      reconciler(simulator).start(simulator.instance, window)
      store.publish(delayed, compare(store.read(delayed)))
      val incomparable = store.open(simulator.instance, window)
      store.saveManifest(incomparable, providerOlder)
      store.savePage(incomparable, "WINDOW", page(providerOlder, simulator))
      store.freeze(incomparable, limits.records)
      val keys = local.providerRequestId.value.toString()
      store.savePage(incomparable, "KEYS", simulator.client(limits).page(providerOlder, "keys", keys))
      store.publish(incomparable, compare(store.read(incomparable)))
      assertThat(transitions(local)).containsExactly("CONFIRMED", "CLEAR")
      assertThat(store.read(incomparable).stage).isEqualTo("COMPLETE")
    }
  }

  private fun ready(simulator: ReconciliationSimulator): UUID {
    val (id, manifest) = staged(simulator)
    store.savePage(id, "WINDOW", page(manifest, simulator))
    store.freeze(id, limits.records)
    val keys = store.read(id).internal.single().request.toString()
    store.savePage(id, "KEYS", simulator.client(limits).page(manifest, "keys", keys))
    return id
  }

  private fun record(pin: com.finops.payment.internal.provider.SubmissionPin, outcome: ProviderOutcome) {
    check(submissions.record(pin, evidence(pin.payment, 2, outcome), budget) == "RECORDED")
  }

  private fun transitions(payment: PaymentIntent): List<String> = observer.queryForList(
    """select t.state from finops_reconciliation.finding_transition t
       join finops_reconciliation.finding f on f.id = t.finding_id
       where f.request_id = ? and f.kind = 'MISSING_PROVIDER' order by t.recorded_at""",
    String::class.java,
    payment.providerRequestId.value,
  )

  private fun activeFindings(run: UUID) = reconciler(null).replay(run)
    .filter { it.state == FindingState.CONFIRMED }.map(Observation::kind)
}
