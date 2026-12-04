package com.finops.payment.internal.provider

import com.fasterxml.jackson.core.JacksonException
import com.finops.payment.ProviderRequestId
import com.finops.payment.internal.PaymentProvider
import com.finops.payment.internal.ProviderStatus
import com.finops.payment.internal.ProviderSubmission
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.time.DateTimeException
import java.util.UUID
import java.util.concurrent.Executors
import org.springframework.http.HttpStatus

private const val LISTEN_BACKLOG = 32

internal class SimulatorServer(
  address: InetSocketAddress,
  private val credential: String,
  private val provider: PaymentProvider,
  val instance: UUID = UUID.randomUUID(),
  private val exports: SimulatorExports? = null,
) : AutoCloseable {
  init {
    exports?.distinctFrom(credential)
  }

  private val executor = Executors.newVirtualThreadPerTaskExecutor()
  private val server = HttpServer.create(address, LISTEN_BACKLOG).apply {
    executor = this@SimulatorServer.executor
    createContext("/") { exchange -> handle(exchange) }
    start()
  }

  val port: Int get() = server.address.port

  private fun handle(exchange: HttpExchange) {
    exchange.use {
      try {
        route(exchange)
      } catch (_: IllegalArgumentException) {
        exchange.error(HttpStatus.BAD_REQUEST.value(), "INVALID_REQUEST")
      } catch (_: DateTimeException) {
        exchange.error(HttpStatus.BAD_REQUEST.value(), "INVALID_REQUEST")
      } catch (_: ArithmeticException) {
        exchange.error(HttpStatus.BAD_REQUEST.value(), "INVALID_REQUEST")
      } catch (_: JacksonException) {
        exchange.error(HttpStatus.BAD_REQUEST.value(), "INVALID_REQUEST")
      }
    }
  }

  private fun route(exchange: HttpExchange) {
    val supplied = exchange.requestHeaders["Authorization"]?.singleOrNull().orEmpty()
    val path = exchange.requestURI.rawPath
    if (exports != null && (path == EXPORT_PATH || path.startsWith("$EXPORT_PATH/"))) {
      exports.handle(exchange, instance)
      return
    }
    val operation = "/v1/operations/"
    when {
      !MessageDigest.isEqual(supplied.toByteArray(), "Bearer $credential".toByteArray()) ->
        exchange.error(HttpStatus.UNAUTHORIZED.value(), "UNAUTHORIZED")
      path == "/v1/identity" && exchange.requestMethod == "GET" ->
        exchange.reply(HttpStatus.OK.value(), ProviderWire.identity(instance))
      path.startsWith(operation) && exchange.requestMethod in setOf("GET", "POST") ->
        operate(exchange, path.removePrefix(operation))
      else -> exchange.error(HttpStatus.NOT_FOUND.value(), "UNKNOWN_ENDPOINT")
    }
  }

  private fun operate(exchange: HttpExchange, key: String) {
    val reversalLookup = key.endsWith("/reversal")
    val request = ProviderRequestId(ProviderWire.uuid(key.removeSuffix("/reversal")))
    val pin = exchange.requestHeaders[INSTANCE_HEADER]?.singleOrNull()
    if (pin != instance.toString()) return exchange.error(HttpStatus.PRECONDITION_FAILED.value(), "INSTANCE_MISMATCH")
    when {
      reversalLookup && exchange.requestMethod != "GET" -> exchange.error(
        HttpStatus.NOT_FOUND.value(),
        "UNKNOWN_ENDPOINT",
      )
      reversalLookup -> reversal(exchange, request)
      exchange.requestMethod == "POST" -> submit(exchange, request)
      else -> status(exchange, request)
    }
  }

  private fun reversal(exchange: HttpExchange, request: ProviderRequestId) {
    val confirmation = provider.reversal(request)
    if (confirmation == null) {
      exchange.error(HttpStatus.NOT_FOUND.value(), "REVERSAL_UNAVAILABLE")
    } else {
      exchange.reply(HttpStatus.OK.value(), ProviderReversalWire.encode(confirmation))
    }
  }

  private fun submit(exchange: HttpExchange, request: ProviderRequestId) {
    require(exchange.requestHeaders["Content-Type"]?.singleOrNull() == "application/json")
    val intent = ProviderWire.intent(exchange.requestBody.readNBytes(MAX_WIRE_BYTES + 1))
    when (val result = provider.submit(request, intent)) {
      is ProviderSubmission.Confirmed -> exchange.reply(HttpStatus.OK.value(), ProviderWire.snapshot(result.snapshot))
      ProviderSubmission.IntentConflict -> exchange.error(HttpStatus.CONFLICT.value(), "INTENT_CONFLICT")
      ProviderSubmission.Ambiguous -> exchange.close()
    }
  }

  private fun status(exchange: HttpExchange, request: ProviderRequestId) {
    when (val result = provider.status(request)) {
      is ProviderStatus.Found -> exchange.reply(HttpStatus.OK.value(), ProviderWire.snapshot(result.snapshot))
      ProviderStatus.NotExecuted -> exchange.error(HttpStatus.NOT_FOUND.value(), "NOT_EXECUTED")
    }
  }

  private fun HttpExchange.error(status: Int, code: String) = reply(status, """{"code":"$code"}""".toByteArray())

  private fun HttpExchange.reply(status: Int, body: ByteArray) {
    responseHeaders["Content-Type"] = "application/json"
    sendResponseHeaders(status, body.size.toLong())
    responseBody.write(body)
  }

  override fun close() {
    server.stop(0)
    executor.close()
  }
}
