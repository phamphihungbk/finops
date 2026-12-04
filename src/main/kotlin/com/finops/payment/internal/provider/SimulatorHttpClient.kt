package com.finops.payment.internal.provider

import com.fasterxml.jackson.core.JacksonException
import com.finops.payment.PaymentObservation
import com.finops.payment.ProviderIntent
import com.finops.payment.ProviderRequestId
import com.finops.payment.internal.ProviderReversalConfirmation
import com.finops.shared.BoundedHttpBody
import com.finops.shared.HttpBodyTooLarge
import com.finops.shared.Money
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.springframework.http.HttpStatus

internal enum class HttpFailure(val retryable: Boolean, val ambiguous: Boolean) {
  TRANSPORT(true, true),
  TIMEOUT(true, true),
  GATEWAY(true, true),
  CANCELLED(false, true),
  INVALID_RESPONSE(false, true),
  INSTANCE_MISMATCH(false, false),
  INTENT_CONFLICT(false, false),
  AUTHENTICATION(false, false),
  HTTP_ERROR(false, true),
}

internal sealed interface SimulatorReply<out T> {
  data class Received<T>(val value: T, val interrupted: Boolean = false) : SimulatorReply<T>
  data class Failed(val failure: HttpFailure, val interrupted: Boolean = false) : SimulatorReply<Nothing>
}

internal class SimulatorHttpClient(private val settings: ProviderSettings, credential: String) {
  private val authorization = "Bearer " + credential.also {
    require(it.isNotBlank() && it.all { c -> c in '!'..'~' }) { "Invalid simulator credential" }
  }
  private val client = HttpClient.newBuilder().connectTimeout(settings.connect)
    .followRedirects(HttpClient.Redirect.NEVER).build()

  fun identity(budget: Duration): SimulatorReply<UUID> =
    call(request("/v1/identity", budget).GET().build(), budget) { ProviderWire.instance(it.body()) }

  fun submit(
    instance: UUID,
    id: ProviderRequestId,
    intent: ProviderIntent,
    budget: Duration,
    handoffBudget: () -> Duration? = { budget },
  ): SimulatorReply<PaymentObservation.Snapshot>? {
    val body = HttpRequest.BodyPublishers.ofByteArray(ProviderWire.submit(intent))
    val allowed = handoffBudget()?.coerceAtMost(budget) ?: return null
    val post = operation(id, instance, allowed).header("Content-Type", "application/json").POST(body).build()
    return call(post, allowed) { ProviderWire.snapshot(it.body(), id, intent) }
  }

  fun status(
    instance: UUID,
    id: ProviderRequestId,
    intent: ProviderIntent,
    budget: Duration,
  ): SimulatorReply<PaymentObservation.Snapshot?> =
    call(operation(id, instance, budget).GET().build(), budget, allowNotFound = true) {
      if (it.statusCode() == HttpStatus.NOT_FOUND.value()) {
        require(ProviderWire.error(it.body()) == "NOT_EXECUTED")
        null
      } else {
        ProviderWire.snapshot(it.body(), id, intent)
      }
    }

  fun reversal(
    instance: UUID,
    id: ProviderRequestId,
    amount: Money,
    budget: Duration,
  ): SimulatorReply<ProviderReversalConfirmation?> {
    val get = request("/v1/operations/${id.value}/reversal", budget).header(INSTANCE_HEADER, instance.toString())
    return call(get.GET().build(), budget, allowNotFound = true) {
      if (it.statusCode() == HttpStatus.NOT_FOUND.value()) {
        require(ProviderWire.error(it.body()) == "REVERSAL_UNAVAILABLE")
        null
      } else {
        ProviderReversalWire.decode(it.body(), id, amount)
      }
    }
  }

  private fun operation(id: ProviderRequestId, instance: UUID, budget: Duration) =
    request("/v1/operations/${id.value}", budget).header(INSTANCE_HEADER, instance.toString())

  private fun request(path: String, budget: Duration) =
    HttpRequest.newBuilder(settings.baseUrl.resolve(path)).header("Authorization", authorization).timeout(budget)

  private fun <T> call(
    request: HttpRequest,
    budget: Duration,
    allowNotFound: Boolean = false,
    decode: (HttpResponse<ByteArray>) -> T,
  ): SimulatorReply<T> {
    val future = client.sendAsync(request) { BoundedHttpBody(MAX_WIRE_BYTES) }
    return try {
      interpret(future.get(budget.toNanos(), TimeUnit.NANOSECONDS), allowNotFound, false, decode)
    } catch (_: InterruptedException) {
      if (future.isDone && !future.isCompletedExceptionally) {
        interpret(future.join(), allowNotFound, true, decode)
      } else {
        future.cancel(true)
        SimulatorReply.Failed(HttpFailure.CANCELLED, interrupted = true)
      }
    } catch (_: TimeoutException) {
      future.cancel(true)
      SimulatorReply.Failed(HttpFailure.TIMEOUT)
    } catch (failure: ExecutionException) {
      val type = when (failure.cause) {
        is HttpBodyTooLarge -> HttpFailure.INVALID_RESPONSE
        is java.net.http.HttpTimeoutException -> HttpFailure.TIMEOUT
        else -> HttpFailure.TRANSPORT
      }
      SimulatorReply.Failed(type)
    }
  }

  private fun <T> interpret(
    response: HttpResponse<ByteArray>,
    allowNotFound: Boolean,
    interrupted: Boolean,
    decode: (HttpResponse<ByteArray>) -> T,
  ): SimulatorReply<T> {
    val status = response.statusCode()
    return if (status == HttpStatus.OK.value() || (allowNotFound && status == HttpStatus.NOT_FOUND.value())) {
      try {
        require(response.headers().allValues("Content-Type") == listOf("application/json"))
        SimulatorReply.Received(decode(response), interrupted)
      } catch (_: JacksonException) {
        SimulatorReply.Failed(HttpFailure.INVALID_RESPONSE, interrupted)
      } catch (_: IllegalArgumentException) {
        SimulatorReply.Failed(HttpFailure.INVALID_RESPONSE, interrupted)
      } catch (_: ArithmeticException) {
        SimulatorReply.Failed(HttpFailure.INVALID_RESPONSE, interrupted)
      }
    } else {
      SimulatorReply.Failed(status.failure(), interrupted)
    }
  }

  private fun Int.failure() = when (HttpStatus.resolve(this)) {
    HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN -> HttpFailure.AUTHENTICATION
    HttpStatus.CONFLICT -> HttpFailure.INTENT_CONFLICT
    HttpStatus.PRECONDITION_FAILED -> HttpFailure.INSTANCE_MISMATCH
    HttpStatus.BAD_GATEWAY, HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.GATEWAY_TIMEOUT -> HttpFailure.GATEWAY
    else -> HttpFailure.HTTP_ERROR
  }
}
