package com.finops.notification

import com.finops.notification.internal.NotificationDatabase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.kafka.listener.KafkaMessageListenerContainer

internal class NotificationConcurrencyTest : NotificationFixture() {
  @Test
  fun `NT-13 competing Kafka consumers commit one notification across duplicate source positions`() {
    val env = environment()
    val event = newEvent()
    val arrivals = CountDownLatch(2)
    NotificationDatabase(env.settings.database).use { firstDatabase ->
      NotificationDatabase(env.settings.database).use { secondDatabase ->
        val first = notifyListener(env, firstDatabase) {
          arrivals.countDown()
          check(arrivals.await(10, SECONDS))
          firstDatabase.store.process(it)
        }
        val second = notifyListener(env, secondDatabase) {
          arrivals.countDown()
          check(arrivals.await(10, SECONDS))
          secondDatabase.store.process(it)
        }
        running(first) {
          running(second) {
            await("both Notifications group members share partitions") {
              first.assignedPartitions?.size == 1 && second.assignedPartitions?.size == 1
            }
            send(env.completion, event, partition = 0)
            send(env.completion, event, partition = 1)
            await("both broker positions acknowledged") { offset(env) == 1L && offset(env, 1) == 1L }
            assertThat(receipt(event)).isEqualTo(1)
            assertThat(effect(event)).isNotNull()
          }
        }
      }
    }
  }

  @Test
  fun `NT-23 bounded shutdown stops new records and restart recovers unfinished processing`() {
    val env = environment()
    val first = newEvent()
    val second = newEvent()
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    send(env.completion, first, partition = 0)
    send(env.completion, second, partition = 0)
    NotificationDatabase(env.settings.database).use { database ->
      val listener = notifyListener(env, database) {
        entered.countDown()
        check(release.await(10, SECONDS))
        error("test stops before writing the in-flight effect")
      }
      stopWhileActive(listener, entered, release)
      assertThat(effect(first)).isNull()
      assertThat(effect(second)).isNull()
      assertThat(offset(env)).isNull()
      running(notifyListener(env, database)) {
        await("replacement handled pending records") { offset(env) == 2L }
        assertThat(effect(first)).isNotNull()
        assertThat(effect(second)).isNotNull()
      }
    }
  }

  private fun stopWhileActive(
    listener: KafkaMessageListenerContainer<ByteArray, ByteArray>,
    entered: CountDownLatch,
    release: CountDownLatch,
  ) {
    listener.start()
    try {
      check(entered.await(10, SECONDS))
      Executors.newSingleThreadExecutor().use { worker ->
        val stop = worker.submit { listener.stop() }
        try {
          await("shutdown initiated") { !listener.isRunning }
        } finally {
          release.countDown()
        }
        stop.get(10, SECONDS)
      }
    } finally {
      release.countDown()
      listener.stop()
    }
  }
}
