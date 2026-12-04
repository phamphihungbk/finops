package com.finops.payment

import com.finops.payment.internal.provider.INSTANCE_HEADER
import com.finops.payment.internal.provider.ProviderWire
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

internal object ProviderHttpFaultProcess {
  @JvmStatic
  fun main(args: Array<String>) {
    val pin = UUID.randomUUID()
    val input = System.`in`.bufferedReader()
    val replies = args[2].split(',').iterator()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", args[0].toInt()), 16)
    server.executor = Executors.newVirtualThreadPerTaskExecutor()
    server.createContext("/v1/identity") { it.use { reply(it, 200, ProviderWire.identity(pin)) } }
    server.createContext("/v1/operations/") { exchange ->
      exchange.use {
        check(exchange.requestHeaders.getFirst(INSTANCE_HEADER) == pin.toString())
        val method = if (exchange.requestMethod == "GET") "STATUS" else "SUBMIT"
        println("$method ${exchange.requestURI.path.substringAfterLast('/')}")
        when (val next = synchronized(replies) { if (replies.hasNext()) replies.next() else "500" }) {
          "stall" -> Thread.sleep(8000)
          "barrier-503" -> {
            check(input.readLine() == "status")
            reply(exchange, 503, "{}".toByteArray())
          }
          "invalid" -> reply(exchange, 200, """{"unknown":true}""".toByteArray())
          "mismatch" -> reply(exchange, 200, mismatchedSnapshot())
          else -> reply(exchange, next.toInt(), "{}".toByteArray())
        }
      }
    }
    server.start()
    println("READY ${server.address.port} $pin")
    CountDownLatch(1).await()
  }

  private fun reply(exchange: HttpExchange, status: Int, bytes: ByteArray) {
    exchange.responseHeaders["Content-Type"] = "application/json"
    exchange.sendResponseHeaders(status, bytes.size.toLong())
    exchange.responseBody.write(bytes)
  }

  private fun mismatchedSnapshot(): ByteArray = """
    {"beneficiaryReference":"wrong","amountMinor":425,"currency":"EUR","requestId":"${UUID.randomUUID()}",
     "revision":1,"outcome":"SUCCEEDED"}
  """.trimIndent().toByteArray()
}
