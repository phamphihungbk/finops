package com.finops.payment.internal

import com.finops.payment.ExportExecution
import com.finops.payment.PaymentObservation
import com.finops.payment.ProviderIntent
import com.finops.payment.ProviderOutcome
import com.finops.payment.ProviderRequestId
import java.time.Clock
import java.time.Instant

internal sealed interface SubmissionStep {
  data class Execute(val outcome: ProviderOutcome) : SubmissionStep
  data object TimeoutBeforeExecution : SubmissionStep
  data class LoseResponseAfterExecution(val outcome: ProviderOutcome) : SubmissionStep
}

internal class SimulatedPaymentProvider(
  scripts: Map<ProviderRequestId, List<SubmissionStep>>,
  private val initialOutcome: ProviderOutcome? = null,
  private val clock: Clock = Clock.systemUTC(),
) : PaymentProvider {
  private val remainingSteps = scripts.mapValues { (_, steps) -> ArrayDeque(steps) }
  private val bindings = mutableMapOf<ProviderRequestId, Binding>()

  private var executionCount = 0L
  private val historyStart = clock.instant()

  private class Binding(val intent: ProviderIntent, var snapshot: PaymentObservation.Snapshot? = null) {
    var firstExecution: Instant? = null
    var position: Long = 0
  }

  @Synchronized
  fun capture(limit: Int): ExecutionCapture {
    require(executionCount <= limit) { "Snapshot record limit exceeded" }
    val captured = clock.instant()
    val rows = bindings.values.mapNotNull { binding ->
      binding.snapshot?.let {
        ExportExecution(
          binding.position,
          it.requestId.value,
          checkNotNull(binding.firstExecution).toString(),
          it.intent.beneficiaryReference,
          it.intent.amount.minorUnits,
          it.intent.amount.currency.code,
          it.outcome,
          it.revision,
        )
      }
    }
    return ExecutionCapture(captured, historyStart, rows)
  }

  @Synchronized
  override fun submit(requestId: ProviderRequestId, intent: ProviderIntent): ProviderSubmission {
    val binding = bindings.getOrPut(requestId) { Binding(intent) }
    val snapshot = binding.snapshot
    return when {
      binding.intent != intent -> ProviderSubmission.IntentConflict
      snapshot != null -> ProviderSubmission.Confirmed(snapshot)
      else -> executeStep(requestId, binding)
    }
  }

  private fun executeStep(requestId: ProviderRequestId, binding: Binding): ProviderSubmission {
    val step = remainingSteps[requestId]?.removeFirstOrNull()
      ?: SubmissionStep.Execute(checkNotNull(initialOutcome) { "No submission step configured" })
    return when (step) {
      is SubmissionStep.Execute -> ProviderSubmission.Confirmed(execute(requestId, binding, step.outcome))
      SubmissionStep.TimeoutBeforeExecution -> ProviderSubmission.Ambiguous
      is SubmissionStep.LoseResponseAfterExecution -> {
        execute(requestId, binding, step.outcome)
        ProviderSubmission.Ambiguous
      }
    }
  }

  @Synchronized
  override fun status(requestId: ProviderRequestId): ProviderStatus =
    bindings[requestId]?.snapshot?.let(ProviderStatus::Found) ?: ProviderStatus.NotExecuted

  @Synchronized
  fun advance(requestId: ProviderRequestId, outcome: ProviderOutcome): PaymentObservation.Snapshot {
    val binding = checkNotNull(bindings[requestId]) { "No simulated operation" }
    val current = checkNotNull(binding.snapshot) { "No executed simulated operation" }
    require(current.outcome == ProviderOutcome.PENDING && outcome != ProviderOutcome.PENDING) {
      "Only a pending operation can advance to a terminal outcome"
    }
    return current.copy(revision = current.revision + 1, outcome = outcome).also { binding.snapshot = it }
  }

  private fun execute(
    requestId: ProviderRequestId,
    binding: Binding,
    outcome: ProviderOutcome,
  ): PaymentObservation.Snapshot {
    binding.firstExecution = clock.instant()
    binding.position = ++executionCount
    return PaymentObservation.Snapshot(requestId, 1, binding.intent, outcome).also { binding.snapshot = it }
  }
}

internal data class ExecutionCapture(
  val capturedAt: Instant,
  val historyStart: Instant,
  val rows: List<ExportExecution>,
)
