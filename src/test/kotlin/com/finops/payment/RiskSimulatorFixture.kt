package com.finops.payment

import com.finops.risk.RiskOutcome
import com.finops.risk.RiskRequest
import com.finops.risk.internal.RISK_PATH
import com.finops.risk.internal.RiskHttpClient
import com.finops.risk.internal.RiskSigner
import com.finops.risk.internal.RiskSimulator
import com.finops.risk.internal.riskJson
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

internal const val RISK_TEST_CREDENTIAL = "synthetic-risk-bearer"
internal val RISK_TEST_KEY: UUID = UUID.fromString("6ac9cba1-1450-4ba9-8ff0-6fe42f765e76")
internal val RISK_TEST_SECRET = ByteArray(32) { (it + 1).toByte() }
internal val RISK_TEST_TIME: Instant = Instant.parse("2035-09-10T12:00:00Z")

internal object RiskSimulatorFixture {
  @JvmStatic
  fun main(args: Array<String>) {
    val mode = args[0]
    val now = Instant.parse(args[1])
    val key = UUID.fromString(args[2])
    if (mode == "NORMAL") {
      RiskSimulator(
        InetSocketAddress("127.0.0.1", 0),
        RISK_TEST_CREDENTIAL,
        signer(key, now),
      ).use { simulator ->
        println("READY ${simulator.port}")
        System.`in`.bufferedReader().readLine()
      }
    } else {
      faultServer(mode, now, key)
    }
  }

  private fun faultServer(mode: String, now: Instant, key: UUID) {
    val requestCount = AtomicInteger()
    val input = System.`in`.bufferedReader()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 16)
    server.executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()
    server.createContext(RISK_PATH) { exchange ->
      exchange.use {
        val request = riskJson.readValue(it.requestBody, RiskRequest::class.java)
        val attempt = requestCount.incrementAndGet()
        if (mode.startsWith("BARRIER") && attempt == 1) {
          println("WAITING")
          check(input.readLine() == "continue")
        }
        val offset = if (mode == "NEAR_EXPIRY") 19L else 30L
        val expired = mode == "EXPIRED" || attempt == 1 && (mode.startsWith("EXPIRED_THEN") || mode == "NEAR_EXPIRY")
        val responseSigner = signer(key, if (expired) now.minusSeconds(offset) else now)
        respond(it, mode, request, responseSigner, attempt)
      }
    }
    server.start()
    println("READY ${server.address.port}")
    java.util.concurrent.CountDownLatch(1).await()
  }

  private fun respond(http: HttpExchange, mode: String, request: RiskRequest, signer: RiskSigner, attempt: Int) {
    val text = when {
      mode == "TIMEOUT" -> {
        Thread.sleep(8000)
        "{}"
      }
      mode == "MALFORMED" || mode == "EXPIRED_THEN_BAD" && attempt > 1 || mode == "BARRIER_BAD" && attempt == 1 ->
        """{"unknown":true}"""
      mode == "WRONG_COMMAND" -> riskJson.writeValueAsString(signer.decide(request.copy(fingerprint = "0".repeat(64))))
      mode == "BAD_TAG" -> riskJson.writeValueAsString(signer.decide(request).copy(tag = "0".repeat(64)))
      mode == "EXPIRED_THEN_DENY" && attempt > 1 ->
        riskJson.writeValueAsString(signer.sign(request, RiskOutcome.DENY))
      else -> riskJson.writeValueAsString(signer.decide(request))
    }
    val raw = text.toByteArray()
    http.responseHeaders.set("Content-Type", "application/json")
    http.sendResponseHeaders(200, raw.size.toLong())
    http.responseBody.write(raw)
  }

  private fun signer(key: UUID, now: Instant) =
    RiskSigner(key, RISK_TEST_SECRET, Duration.ofSeconds(20), Clock.fixed(now, ZoneOffset.UTC))
}

internal class RiskSimulatorProcess(mode: String = "NORMAL", now: Instant = RISK_TEST_TIME, key: UUID = RISK_TEST_KEY) :
  AutoCloseable {
  private val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
  private val process = ProcessBuilder(
    java,
    "-cp",
    System.getProperty("finops.test.runtimeClasspath"),
    RiskSimulatorFixture::class.java.name,
    mode,
    now.toString(),
    key.toString(),
  ).redirectErrorStream(true).start()
  private val lines = LinkedBlockingQueue<String>()
  private val reader = Thread.ofVirtual().start { process.inputReader().useLines { it.forEach(lines::put) } }
  private val input = process.outputWriter()
  private val ready = checkNotNull(lines.poll(8, SECONDS)).split(" ").also { check(it.first() == "READY") }
  val url: URI = URI("http://127.0.0.1:${ready[1]}")

  fun client(timeout: Duration = Duration.ofSeconds(3)) = RiskHttpClient(url, RISK_TEST_CREDENTIAL, timeout)

  fun awaitRequest() = check(lines.poll(8, SECONDS) == "WAITING")

  fun proceed() {
    input.write("continue\n")
    input.flush()
  }

  override fun close() {
    process.destroyForcibly()
    check(process.waitFor(5, SECONDS))
    reader.join(500)
  }
}
