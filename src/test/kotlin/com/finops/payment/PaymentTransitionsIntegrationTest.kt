package com.finops.payment

import com.finops.payment.internal.PaymentTransition
import com.finops.payment.internal.PaymentTransition.AlreadyRecorded
import com.finops.payment.internal.PaymentTransition.Recorded
import com.finops.payment.internal.PaymentTransition.Rejection
import com.finops.payment.internal.PostgresPaymentRepository
import com.finops.payment.internal.ProviderSubmission
import com.finops.payment.internal.SimulatedPaymentProvider
import com.finops.payment.internal.SubmissionStep
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.invariants.SnapshotReader
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class PaymentTransitionsIntegrationTest : PaymentFixture() {
  @Test
  fun `created intents reject both forms of provider input without changing the row`() {
    val payment = created()
    unchanged(payment, 0, evidence(payment, 1, ProviderOutcome.SUCCEEDED), Rejection.ILLEGAL_TRANSITION)
    unchanged(payment, 0, PaymentObservation.Ambiguous(1), Rejection.ILLEGAL_TRANSITION)
  }

  @Test
  fun `pending advances to terminal while local state and financial effects stay unchanged`() {
    val cases = listOf(ProviderOutcome.SUCCEEDED, ProviderOutcome.REJECTED).associateWith { submitted() }
    val financial = SnapshotReader(observerSource)
    val before = financial.capture()
    val accountsBefore = observer.queryForList("select * from finops.account order by id")
    val outboxBefore = observer.queryForList("select * from finops.outbox_event order by event_id")
    for ((outcome, payment) in cases) {
      val pending = evidence(payment, 1, ProviderOutcome.PENDING)
      val terminal = evidence(payment, 2, outcome)
      assertThat(transitions.record(payment.id, 0, pending)).isEqualTo(Recorded)
      assertThat(repository.find(payment.id)?.providerEvidence).isEqualTo(pending)
      assertThat(transitions.record(payment.id, 1, terminal)).isEqualTo(Recorded)
      val loaded = PostgresPaymentRepository(observer).find(payment.id)
      assertThat(loaded).isEqualTo(
        payment.copy(
          version = 2,
          providerEvidence = terminal,
          updatedAt = checkNotNull(loaded).updatedAt,
        ),
      )
      unchanged(payment, 0, terminal, AlreadyRecorded)
      unchanged(payment, 2, pending, Rejection.STALE_EVIDENCE)
    }
    assertThat(financial.capture()).isEqualTo(before)
    assertThat(observer.queryForList("select * from finops.account order by id")).isEqualTo(accountsBefore)
    assertThat(observer.queryForList("select * from finops.outbox_event order by event_id")).isEqualTo(outboxBefore)
  }

  @Test
  fun `identity mismatch and version conflicts make no change`() {
    val payment = submitted()
    val match = evidence(payment, 1, ProviderOutcome.PENDING)
    val mismatches = listOf(
      match.copy(requestId = ProviderRequestId(UUID.randomUUID())),
      match.copy(intent = match.intent.copy(beneficiaryReference = beneficiary.lowercase())),
      match.copy(intent = match.intent.copy(amount = Money.of("4.26", Currency.EUR))),
      match.copy(intent = match.intent.copy(amount = Money.ofMinorUnits(425, Currency.JPY))),
    )
    mismatches.forEach { unchanged(payment, 0, it, Rejection.INTENT_MISMATCH) }
    unchanged(payment, 7, match, Rejection.VERSION_CONFLICT)
    unchanged(payment, 7, PaymentObservation.Ambiguous(1), Rejection.VERSION_CONFLICT)
    assertThat(transitions.record(PaymentId(UUID.randomUUID()), 0, match)).isEqualTo(Rejection.NOT_FOUND)
  }

  @Test
  fun `contradictory or reissued evidence cannot replace the original snapshot`() {
    val payment = submitted()
    val pending = evidence(payment, 2, ProviderOutcome.PENDING)
    val terminal = evidence(payment, 4, ProviderOutcome.SUCCEEDED)
    assertThat(transitions.record(payment.id, 0, pending)).isEqualTo(Recorded)
    unchanged(payment, 1, pending.copy(revision = 3), Rejection.EVIDENCE_CONFLICT)
    unchanged(payment, 1, pending.copy(outcome = ProviderOutcome.REJECTED), Rejection.EVIDENCE_CONFLICT)
    unchanged(payment, 1, pending.copy(revision = 1), Rejection.STALE_EVIDENCE)
    assertThat(transitions.record(payment.id, 1, terminal)).isEqualTo(Recorded)
    for (conflict in listOf(
      terminal.copy(outcome = ProviderOutcome.REJECTED),
      terminal.copy(revision = 3, outcome = ProviderOutcome.REJECTED),
      terminal.copy(revision = 5, outcome = ProviderOutcome.REJECTED),
      terminal.copy(revision = 3),
      terminal.copy(revision = 5),
      pending.copy(revision = 5),
    )) {
      unchanged(payment, 2, conflict, Rejection.EVIDENCE_CONFLICT)
    }
  }

  @Test
  fun `newer timeouts preserve evidence while repeated or older timeouts make no change`() {
    val payment = submitted()
    assertThat(transitions.record(payment.id, 0, PaymentObservation.Ambiguous(1))).isEqualTo(Recorded)
    assertThat(repository.find(payment.id)?.providerEvidence).isNull()
    val pending = evidence(payment, 1, ProviderOutcome.PENDING)
    assertThat(transitions.record(payment.id, 1, pending)).isEqualTo(Recorded)
    assertThat(transitions.record(payment.id, 2, PaymentObservation.Ambiguous(2))).isEqualTo(Recorded)
    assertThat(repository.find(payment.id)?.providerEvidence).isEqualTo(pending)
    val terminal = evidence(payment, 2, ProviderOutcome.REJECTED)
    assertThat(transitions.record(payment.id, 3, terminal)).isEqualTo(Recorded)
    assertThat(transitions.record(payment.id, 4, PaymentObservation.Ambiguous(3))).isEqualTo(Recorded)
    val loaded = checkNotNull(repository.find(payment.id))
    assertThat(loaded).isEqualTo(
      payment.copy(
        version = 5,
        providerEvidence = terminal,
        latestAmbiguity = PaymentObservation.Ambiguous(3),
        updatedAt = loaded.updatedAt,
      ),
    )
    unchanged(payment, 0, PaymentObservation.Ambiguous(3), AlreadyRecorded)
    unchanged(payment, 5, PaymentObservation.Ambiguous(2), Rejection.STALE_OBSERVATION)
  }

  @Test
  fun `the real payment store retains simulator evidence delivered out of order`() {
    val payment = submitted()
    val key = payment.providerRequestId
    val provider = SimulatedPaymentProvider(mapOf(key to listOf(SubmissionStep.Execute(ProviderOutcome.PENDING))))
    val pending = (provider.submit(key, payment.intent) as ProviderSubmission.Confirmed).snapshot
    val terminal = provider.advance(key, ProviderOutcome.SUCCEEDED)
    assertThat(transitions.record(payment.id, 0, terminal)).isEqualTo(Recorded)
    unchanged(payment, 1, pending, Rejection.STALE_EVIDENCE)
    assertThat(PostgresPaymentRepository(observer).find(payment.id)?.providerEvidence).isEqualTo(terminal)
  }

  @Test
  fun `both scripted timeout paths persist only a local observation`() {
    val before = submitted()
    val after = submitted()
    val simulator = SimulatedPaymentProvider(
      mapOf(
        before.providerRequestId to listOf(SubmissionStep.TimeoutBeforeExecution),
        after.providerRequestId to listOf(SubmissionStep.LoseResponseAfterExecution(ProviderOutcome.SUCCEEDED)),
      ),
    )
    for (payment in listOf(before, after)) {
      assertThat(simulator.submit(payment.providerRequestId, payment.intent)).isEqualTo(ProviderSubmission.Ambiguous)
      assertThat(transitions.record(payment.id, 0, PaymentObservation.Ambiguous(1))).isEqualTo(Recorded)
      val stored = checkNotNull(PostgresPaymentRepository(observer).find(payment.id))
      assertThat(stored.providerEvidence).isNull()
      assertThat(stored.latestAmbiguity).isEqualTo(PaymentObservation.Ambiguous(1))
      assertThat(stored.lifecycle).isEqualTo(PaymentLifecycle.SUBMISSION_STARTED)
    }
  }

  private fun unchanged(
    payment: PaymentIntent,
    version: Long,
    observation: PaymentObservation,
    expected: PaymentTransition,
  ) {
    val before = row(payment.id)
    assertThat(transitions.record(payment.id, version, observation)).isEqualTo(expected)
    assertThat(row(payment.id)).isEqualTo(before)
  }
}
