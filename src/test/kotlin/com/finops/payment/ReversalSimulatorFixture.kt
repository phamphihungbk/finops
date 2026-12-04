package com.finops.payment

import com.finops.payment.internal.PaymentProvider
import com.finops.payment.internal.ProviderReversalConfirmation
import com.finops.payment.internal.SimulatedPaymentProvider
import com.finops.payment.internal.provider.SimulatorServer
import com.finops.shared.Currency
import com.finops.shared.Money
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal object ReversalSimulatorFixture {
  @JvmStatic
  fun main(args: Array<String>) {
    val port = args[0].toInt()
    val key = ProviderRequestId(UUID.fromString(args[1]))
    val reversal = UUID.fromString(args[2])
    val scripted = SimulatedPaymentProvider(emptyMap(), ProviderOutcome.SUCCEEDED)
    val input = System.`in`.bufferedReader()
    val provider = object : PaymentProvider by scripted {
      override fun reversal(requestId: ProviderRequestId): ProviderReversalConfirmation? {
        println("LOOKUP")
        val response = checkNotNull(input.readLine())
        val result = when (response) {
          "missing" -> null
          "amount" -> ProviderReversalConfirmation(reversal, key, Money.ofMinorUnits(7999, Currency.EUR))
          "currency" -> ProviderReversalConfirmation(reversal, key, Money.ofMinorUnits(8000, Currency.JPY))
          "request" -> ProviderReversalConfirmation(reversal, ProviderRequestId(UUID.randomUUID()), amount())
          "identity" -> ProviderReversalConfirmation(UUID.randomUUID(), key, amount())
          else -> ProviderReversalConfirmation(reversal, key, amount())
        }
        println("LOOKED_UP")
        return result
      }

      private fun amount() = Money.ofMinorUnits(8000, Currency.EUR)
    }
    SimulatorServer(InetSocketAddress("127.0.0.1", port), FIXTURE_CREDENTIAL, provider).use { server ->
      println("READY ${server.port} ${server.instance}")
      CountDownLatch(1).await()
    }
  }
}

internal class ReversalSimulatorProcess(
  key: ProviderRequestId,
  val reversal: UUID = UUID.randomUUID(),
  port: Int = 0,
) : AutoCloseable {
  private val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
  private val process = ProcessBuilder(
    java,
    "-cp",
    System.getProperty("finops.test.runtimeClasspath"),
    ReversalSimulatorFixture::class.java.name,
    port.toString(),
    key.value.toString(),
    reversal.toString(),
  ).apply { redirectErrorStream(true) }.start()
  private val events = LinkedBlockingQueue<String>()
  private val reader = Thread.ofVirtual().start {
    process.inputReader().useLines { it.forEach(events::put) }
  }
  private val input = process.outputWriter()
  private val ready = next().split(' ')
  val port = ready[1].toInt()
  val instance: UUID = UUID.fromString(ready[2])
  val url = URI("http://127.0.0.1:${this.port}")

  fun awaitLookup() {
    check(next() == "LOOKUP")
  }

  fun respond(mode: String = "valid") {
    input.write("$mode\n")
    input.flush()
    check(next() == "LOOKED_UP")
  }

  fun noLookup(): Boolean = events.poll(250, TimeUnit.MILLISECONDS) == null

  private fun next(): String = checkNotNull(events.poll(8, TimeUnit.SECONDS)) { "No simulator JVM event" }

  override fun close() {
    process.destroyForcibly()
    check(process.waitFor(5, TimeUnit.SECONDS))
    reader.join(500)
  }
}
