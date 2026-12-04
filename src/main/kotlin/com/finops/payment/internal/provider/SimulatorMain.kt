package com.finops.payment.internal.provider

import com.finops.payment.ProviderOutcome
import com.finops.payment.exportLimitsFrom
import com.finops.payment.internal.SimulatedPaymentProvider
import java.net.InetSocketAddress
import java.time.Duration

private const val DEFAULT_SIMULATOR_PORT = 8091

fun main() {
  val credential = requireNotNull(System.getenv("FINOPS_SIMULATOR_CREDENTIAL")).also { require(it.isNotBlank()) }
  val port = System.getenv("FINOPS_SIMULATOR_PORT")?.toInt() ?: DEFAULT_SIMULATOR_PORT
  val provider = SimulatedPaymentProvider(emptyMap(), ProviderOutcome.PENDING)
  val exports = System.getenv("FINOPS_SIMULATOR_EXPORT_CREDENTIAL")?.let {
    SimulatorExports(
      it,
      provider,
      exportLimitsFrom(System.getenv()),
      System.getenv("FINOPS_SIMULATOR_SNAPSHOT_TTL")?.let(Duration::parse) ?: Duration.ofMinutes(SNAPSHOT_MINUTES),
      System.getenv("FINOPS_SIMULATOR_SNAPSHOT_CAPACITY")?.toInt() ?: SNAPSHOT_CAPACITY,
    )
  }
  val simulator =
    SimulatorServer(
      InetSocketAddress("127.0.0.1", port),
      credential,
      provider,
      exports = exports,
    )
  Runtime.getRuntime().addShutdownHook(Thread(simulator::close))
  println("Simulator listening on loopback port ${simulator.port}")
}
