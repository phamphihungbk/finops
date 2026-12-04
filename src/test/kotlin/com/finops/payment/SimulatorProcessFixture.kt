package com.finops.payment

import com.finops.payment.internal.PaymentProvider
import com.finops.payment.internal.ProviderStatus
import com.finops.payment.internal.ProviderSubmission
import com.finops.payment.internal.SimulatedPaymentProvider
import com.finops.payment.internal.SubmissionStep
import com.finops.payment.internal.provider.SimulatorServer
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal const val FIXTURE_CREDENTIAL = "synthetic-provider-test"

internal object SimulatorProcessFixture {
  @JvmStatic
  fun main(args: Array<String>) {
    val port = args[0].toInt()
    val key = ProviderRequestId(UUID.fromString(args[1]))
    val scripted = SimulatedPaymentProvider(
      mapOf(
        key to listOf(
          SubmissionStep.TimeoutBeforeExecution,
          SubmissionStep.LoseResponseAfterExecution(ProviderOutcome.SUCCEEDED),
        ),
      ),
      ProviderOutcome.PENDING,
    )
    val input = System.`in`.bufferedReader()
    val provider = object : PaymentProvider {
      override fun submit(requestId: ProviderRequestId, intent: ProviderIntent): ProviderSubmission {
        println("SUBMIT ${requestId.value}")
        return when (checkNotNull(input.readLine())) {
          "reply" -> scripted.submit(requestId, intent).also { println("RESULT") }
          "advanced" -> {
            scripted.submit(requestId, intent)
            ProviderSubmission.Confirmed(scripted.advance(requestId, ProviderOutcome.SUCCEEDED))
              .also { println("RESULT") }
          }
          else -> error("Unknown simulator test command")
        }
      }

      override fun status(requestId: ProviderRequestId): ProviderStatus = scripted.status(requestId)
    }
    SimulatorServer(InetSocketAddress("127.0.0.1", port), FIXTURE_CREDENTIAL, provider).use { server ->
      println("READY ${server.port} ${server.instance}")
      // The parent terminates this isolated process after observing its behavior.
      java.util.concurrent.CountDownLatch(1).await()
    }
  }
}

internal class SimulatorProcess(
  key: UUID,
  port: Int = 0,
  normal: Boolean = false,
  faults: String? = null,
  recoveryScript: String? = null,
) : AutoCloseable {
  private val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
  private val main = when {
    normal -> "com.finops.payment.internal.provider.SimulatorMainKt"
    recoveryScript != null -> RecoverySimulatorProcess::class.java.name
    faults != null -> ProviderHttpFaultProcess::class.java.name
    else -> SimulatorProcessFixture::class.java.name
  }
  private val process = ProcessBuilder(
    java,
    "-cp",
    System.getProperty("finops.test.runtimeClasspath"),
    main,
    port.toString(),
    key.toString(),
    recoveryScript ?: faults.orEmpty(),
  ).apply {
    redirectErrorStream(true)
    environment()["FINOPS_SIMULATOR_CREDENTIAL"] = FIXTURE_CREDENTIAL
    environment()["FINOPS_SIMULATOR_PORT"] = port.toString()
  }.start()
  private val output = LinkedBlockingQueue<String>()
  private val reader = Thread.ofVirtual().start {
    process.inputReader().useLines { lines -> lines.forEach(output::put) }
  }
  private val input = process.outputWriter()
  private val ready = nextLine()
  val port = ready.split(" ").let { if (normal) it.last().toInt() else it[1].toInt() }
  val instance: UUID? = if (normal) null else UUID.fromString(ready.split(" ")[2])
  val url: URI = URI("http://127.0.0.1:${this.port}")

  fun awaitSubmit(request: UUID) {
    check(nextLine() == "SUBMIT $request") { "Expected simulator to receive the submission" }
  }

  fun continueSubmit(command: String = "reply") {
    input.write("$command\n")
    input.flush()
    check(nextLine() == "RESULT") { "Expected simulator to finish the controlled operation" }
  }

  fun awaitStatus(request: UUID) {
    check(nextLine() == "STATUS $request") { "Expected simulator to receive a status lookup" }
  }

  fun continueStatus() {
    input.write("status\n")
    input.flush()
  }

  fun receivedNothing() = output.poll(250, TimeUnit.MILLISECONDS) == null

  private fun nextLine(): String = checkNotNull(output.poll(8, TimeUnit.SECONDS)) { "No simulator process event" }

  override fun close() {
    process.destroyForcibly()
    check(process.waitFor(5, TimeUnit.SECONDS))
    reader.join(500)
  }
}
