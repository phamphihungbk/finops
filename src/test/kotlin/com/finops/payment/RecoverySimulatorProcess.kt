package com.finops.payment

import com.finops.payment.internal.PaymentProvider
import com.finops.payment.internal.ProviderStatus
import com.finops.payment.internal.ProviderSubmission
import com.finops.payment.internal.SimulatedPaymentProvider
import com.finops.payment.internal.SubmissionStep
import com.finops.payment.internal.provider.SimulatorServer
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.CountDownLatch

internal object RecoverySimulatorProcess {
  @JvmStatic
  fun main(args: Array<String>) {
    val script = args[2]
    val key = ProviderRequestId(UUID.fromString(args[1]))
    val lostResponse = when (script) {
      "BEFORE" -> SubmissionStep.TimeoutBeforeExecution
      "AFTER", "BARRIER_SUCCESS" -> SubmissionStep.LoseResponseAfterExecution(ProviderOutcome.SUCCEEDED)
      "REJECTED" -> SubmissionStep.LoseResponseAfterExecution(ProviderOutcome.REJECTED)
      else -> SubmissionStep.LoseResponseAfterExecution(ProviderOutcome.PENDING)
    }
    val simulator = SimulatedPaymentProvider(mapOf(key to listOf(lostResponse)))
    val input = System.`in`.bufferedReader()
    val provider = object : PaymentProvider {
      override fun submit(requestId: ProviderRequestId, intent: ProviderIntent): ProviderSubmission {
        println("SUBMIT ${requestId.value}")
        return simulator.submit(requestId, intent)
      }

      override fun status(requestId: ProviderRequestId): ProviderStatus {
        println("STATUS ${requestId.value}")
        if (script.startsWith("BARRIER")) check(input.readLine() == "status")
        return simulator.status(requestId)
      }
    }
    SimulatorServer(InetSocketAddress("127.0.0.1", args[0].toInt()), FIXTURE_CREDENTIAL, provider).use { server ->
      println("READY ${server.port} ${server.instance}")
      CountDownLatch(1).await()
    }
  }
}
