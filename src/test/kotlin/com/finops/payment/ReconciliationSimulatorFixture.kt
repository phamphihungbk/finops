package com.finops.payment

import com.finops.payment.internal.SimulatedPaymentProvider
import com.finops.payment.internal.provider.ProviderSettings
import com.finops.payment.internal.provider.SimulatorExports
import com.finops.payment.internal.provider.SimulatorHttpClient
import com.finops.payment.internal.provider.SimulatorServer
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal const val RECON_EXPORT_TOKEN = "reconciliation-test-export-only"

internal object ReconciliationSimulatorFixture {
  @JvmStatic
  fun main(args: Array<String>) {
    val clock = AdjustableSimulatorClock(Instant.parse(args[0]))
    val provider = SimulatedPaymentProvider(emptyMap(), ProviderOutcome.PENDING, clock)
    val exports = SimulatorExports(
      RECON_EXPORT_TOKEN,
      provider,
      ttl = Duration.ofSeconds(30),
      capacity = args[1].toInt(),
      clock = clock,
    )
    SimulatorServer(InetSocketAddress("127.0.0.1", 0), FIXTURE_CREDENTIAL, provider, exports = exports).use { server ->
      println("READY ${server.port} ${server.instance}")
      System.`in`.bufferedReader().useLines { commands ->
        commands.forEach { command ->
          val fields = command.split(" ")
          when (fields[0]) {
            "time" -> clock.set(Instant.parse(fields[1]))
            "advance" -> provider.advance(
              ProviderRequestId(UUID.fromString(fields[1])),
              ProviderOutcome.valueOf(fields[2]),
            )
            else -> error("Invalid test instruction")
          }
          println("OK")
        }
      }
    }
  }
}

private class AdjustableSimulatorClock(initial: Instant) : Clock() {
  private val time = AtomicReference(initial)

  fun set(instant: Instant) = time.set(instant)

  override fun instant(): Instant = time.get()

  override fun getZone(): ZoneId = ZoneOffset.UTC

  override fun withZone(zone: ZoneId): Clock = fixed(time.get(), zone)
}

internal class ReconciliationSimulator(start: Instant, capacity: Int = 12) : AutoCloseable {
  private val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
  private val process = ProcessBuilder(
    java,
    "-cp",
    System.getProperty("finops.test.runtimeClasspath"),
    ReconciliationSimulatorFixture::class.java.name,
    start.toString(),
    capacity.toString(),
  ).redirectErrorStream(true).start()
  private val output = process.inputReader()
  private val input = process.outputWriter()
  private val ready = checkNotNull(output.readLine()).split(" ").also { check(it[0] == "READY") }
  val url: URI = URI("http://127.0.0.1:${ready[1]}")
  val instance: UUID = UUID.fromString(ready[2])
  val http = SimulatorHttpClient(ProviderSettings(url), FIXTURE_CREDENTIAL)

  fun client(limits: ExportLimits = ExportLimits()) = PaymentExportClient(url, RECON_EXPORT_TOKEN, limits)

  fun time(instant: Instant) = command("time $instant")

  fun advance(request: ProviderRequestId, outcome: ProviderOutcome) = command("advance ${request.value} $outcome")

  private fun command(line: String) {
    input.write(line)
    input.newLine()
    input.flush()
    check(output.readLine() == "OK")
  }

  override fun close() {
    input.close()
    if (!process.waitFor(5, TimeUnit.SECONDS)) {
      process.destroyForcibly()
      check(process.waitFor(5, TimeUnit.SECONDS))
    }
    output.close()
  }
}
