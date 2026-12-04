package com.finops.shared

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Flow

internal class HttpBodyTooLarge : IOException("HTTP response exceeded its size limit")

internal class BoundedHttpBody(private val maxBytes: Int) : HttpResponse.BodySubscriber<ByteArray> {
  private val result = CompletableFuture<ByteArray>()
  private val bytes = ByteArrayOutputStream()
  private lateinit var subscription: Flow.Subscription

  override fun getBody(): CompletionStage<ByteArray> = result

  override fun onSubscribe(subscription: Flow.Subscription) {
    this.subscription = subscription
    subscription.request(1)
  }

  override fun onNext(item: List<ByteBuffer>) {
    if (item.sumOf { it.remaining().toLong() } + bytes.size() > maxBytes) {
      result.completeExceptionally(HttpBodyTooLarge())
      subscription.cancel()
      return
    }
    for (buffer in item) bytes.write(ByteArray(buffer.remaining()).also { buffer.get(it) })
    subscription.request(1)
  }

  override fun onError(throwable: Throwable) {
    result.completeExceptionally(throwable)
  }

  override fun onComplete() {
    result.complete(bytes.toByteArray())
  }
}
