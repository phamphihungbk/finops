package com.finops.risk.internal

import com.fasterxml.jackson.core.JacksonException
import com.finops.risk.RiskEnvelope
import com.finops.risk.RiskOutcome
import com.finops.risk.RiskRequest
import com.finops.risk.WIRE_VERSION
import com.finops.shared.Currency
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.springframework.http.HttpStatus

private const val SERVER_BACKLOG = 16
private const val MINIMUM_KEY_BYTES = 32
private const val DEFAULT_RISK_PORT = 8092
private const val DEFAULT_APPROVAL_SECONDS = 20L
private const val SYNTHETIC_ALLOW_MINOR = 1_000_000L

internal class RiskSigner(
  private val key: UUID,
  secret: ByteArray,
  private val ttl: Duration = Duration.ofSeconds(DEFAULT_APPROVAL_SECONDS),
  private val clock: Clock = Clock.systemUTC(),
) {
  init {
    require(secret.size >= MINIMUM_KEY_BYTES && ttl.toMillis() > 0)
  }

  private val signingKey = SecretKeySpec(secret, "HmacSHA256")

  fun decide(request: RiskRequest): RiskEnvelope =
    sign(request, if (request.amountMinor <= SYNTHETIC_ALLOW_MINOR) RiskOutcome.ALLOW else RiskOutcome.DENY)

  fun sign(request: RiskRequest, outcome: RiskOutcome): RiskEnvelope {
    require(request.version == WIRE_VERSION && request.amountMinor > 0)
    require(request.currency in Currency.entries.map(Currency::code) && tagPattern.matches(request.fingerprint))
    val issue = clock.instant().toEpochMilli()
    val decision = RiskEnvelope(
      WIRE_VERSION, request.kind, request.amountMinor, request.currency, request.fingerprint,
      UUID.randomUUID(), key, issue, Math.addExact(issue, ttl.toMillis()), outcome, "",
    )
    val mac = Mac.getInstance(signingKey.algorithm).apply { init(signingKey) }
    return decision.copy(tag = HexFormat.of().formatHex(mac.doFinal(decision.authenticatedBytes())))
  }
}

internal class RiskSimulator(
  address: InetSocketAddress,
  private val credential: String,
  private val signer: RiskSigner,
) : AutoCloseable {
  init {
    require(credential.isNotBlank())
  }

  private val executor = Executors.newVirtualThreadPerTaskExecutor()
  private val server = HttpServer.create(address, SERVER_BACKLOG).apply {
    executor = this@RiskSimulator.executor
    createContext("/") { exchange -> handle(exchange) }
    start()
  }

  val port: Int get() = server.address.port

  private fun handle(exchange: HttpExchange) {
    exchange.use {
      try {
        route(exchange)
      } catch (_: JacksonException) {
        reply(exchange, HttpStatus.BAD_REQUEST)
      } catch (_: IllegalArgumentException) {
        reply(exchange, HttpStatus.BAD_REQUEST)
      }
    }
  }

  private fun route(exchange: HttpExchange) {
    val supplied = exchange.requestHeaders["Authorization"]?.singleOrNull().orEmpty()
    val authenticated = MessageDigest.isEqual(supplied.toByteArray(), "Bearer $credential".toByteArray())
    when {
      !authenticated -> reply(exchange, HttpStatus.UNAUTHORIZED)
      exchange.requestURI.rawPath != RISK_PATH -> reply(exchange, HttpStatus.NOT_FOUND)
      exchange.requestMethod != "POST" -> reply(exchange, HttpStatus.METHOD_NOT_ALLOWED)
      else -> decide(exchange)
    }
  }

  private fun decide(exchange: HttpExchange) {
    require(exchange.requestHeaders["Content-Type"]?.singleOrNull() == "application/json")
    val bytes = exchange.requestBody.readNBytes(MAX_RISK_BODY + 1)
    require(bytes.size <= MAX_RISK_BODY)
    val request = riskJson.readValue(bytes, RiskRequest::class.java)
    reply(exchange, HttpStatus.OK, signer.decide(request))
  }

  private fun reply(exchange: HttpExchange, status: HttpStatus, body: RiskEnvelope? = null) {
    val bytes = riskJson.writeValueAsBytes(body ?: mapOf("status" to status.value()))
    exchange.responseHeaders.set("Content-Type", "application/json")
    exchange.responseHeaders.set("Cache-Control", "no-store")
    exchange.sendResponseHeaders(status.value(), bytes.size.toLong())
    exchange.responseBody.write(bytes)
  }

  override fun close() {
    server.stop(0)
    executor.close()
  }
}

fun main() {
  val env = System.getenv()
  val signer = RiskSigner(
    UUID.fromString(requireNotNull(env["FINOPS_RISK_SIGNING_KEY_ID"])),
    HexFormat.of().parseHex(requireNotNull(env["FINOPS_RISK_SIGNING_KEY_HEX"])),
    env["FINOPS_RISK_APPROVAL_TTL"]?.let(Duration::parse) ?: Duration.ofSeconds(DEFAULT_APPROVAL_SECONDS),
  )
  val port = env["FINOPS_RISK_PORT"]?.toInt() ?: DEFAULT_RISK_PORT
  val simulator = RiskSimulator(InetSocketAddress("127.0.0.1", port), requireNotNull(env["FINOPS_RISK_BEARER"]), signer)
  Runtime.getRuntime().addShutdownHook(Thread(simulator::close))
  println("Risk simulator listening on loopback port ${simulator.port}")
}
