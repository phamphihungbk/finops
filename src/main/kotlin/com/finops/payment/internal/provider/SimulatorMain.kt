package com.finops.payment.internal.provider

import com.finops.payment.ProviderOutcome
import com.finops.payment.internal.SimulatedPaymentProvider
import java.net.InetSocketAddress

private const val DEFAULT_SIMULATOR_PORT = 8091

fun main() {
  val credential = requireNotNull(System.getenv("FINOPS_SIMULATOR_CREDENTIAL")).also { require(it.isNotBlank()) }
  val port = System.getenv("FINOPS_SIMULATOR_PORT")?.toInt() ?: DEFAULT_SIMULATOR_PORT
  val simulator =
    SimulatorServer(
      InetSocketAddress("127.0.0.1", port),
      credential,
      SimulatedPaymentProvider(emptyMap(), ProviderOutcome.PENDING),
    )
  Runtime.getRuntime().addShutdownHook(Thread(simulator::close))
  println("Simulator listening on loopback port ${simulator.port}")
}
