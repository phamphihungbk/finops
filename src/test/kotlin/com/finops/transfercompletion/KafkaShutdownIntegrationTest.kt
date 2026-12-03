package com.finops.transfercompletion

import com.finops.outbox.internal.KafkaOutboxPublisher
import com.finops.outbox.internal.OutboxWorker
import com.finops.transfercompletion.internal.completionListener
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit.SECONDS
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertTimeout
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

internal class KafkaShutdownIntegrationTest : KafkaDeliveryFixture() {
  @Autowired
  private lateinit var worker: OutboxWorker

  @Test
  fun `publisher shutdown stops new claims and leaves uncertain delivery recoverable`() {
    val settings = settings()
    settings.timing.shutdownMillis = 250
    val inFlight = event(post())
    val entered = CountDownLatch(1)
    val interrupted = CountDownLatch(1)
    val delegate = AuthenticatedKafka.producer(settings)
    val delayed = object : Producer<ByteArray, ByteArray> by delegate {
      override fun send(record: ProducerRecord<ByteArray, ByteArray>): Future<RecordMetadata> {
        val sent = delegate.send(record)
        sent.get(10, SECONDS)
        entered.countDown()
        try {
          CountDownLatch(1).await()
          return sent
        } catch (failure: InterruptedException) {
          interrupted.countDown()
          throw failure
        }
      }
    }
    KafkaOutboxPublisher(worker, settings, delayed).use { publisher ->
      publisher.start()
      check(entered.await(12, SECONDS))
      val waiting = event(post())
      assertTimeout(Duration.ofSeconds(3)) { publisher.stop() }
      check(interrupted.await(5, SECONDS))
      assertThat(published(inFlight)).isFalse()
      assertThat(
        jdbc.queryForObject(
          "select lease_token is null from finops.outbox_event where event_id = ?",
          Boolean::class.java,
          waiting,
        ),
      ).isTrue()
    }
    jdbc.update(
      "update finops.outbox_event set expires_at = clock_timestamp(), next_eligible_at = now() where event_id = ?",
      inFlight,
    )
    KafkaOutboxPublisher(worker, settings, AuthenticatedKafka.producer(settings)).use { it.publishOne() }
    assertThat(published(inFlight)).isTrue()
  }

  @Test
  fun `consumer shutdown preserves unfinished record for a later owner`() {
    val settings = settings()
    settings.timing.shutdownMillis = 250
    val event = newEvent()
    val metadata = send(settings, event)
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val listener = completionListener(settings) {
      entered.countDown()
      release.await(15, SECONDS)
      error("Test listener stopped before database processing")
    }
    listener.start()
    try {
      check(entered.await(15, SECONDS))
      assertTimeout(Duration.ofSeconds(3)) { listener.stop() }
      assertThat(groupOffset(settings, metadata.partition())).isNull()
      assertThat(receiptCount(event)).isZero()
    } finally {
      release.countDown()
    }
    withDatabase(settings) { store ->
      val restarted = completionListener(settings, process = store::process)
      restarted.start()
      try {
        await("redelivery after shutdown") { groupOffset(settings, metadata.partition()) == 1L }
        assertThat(projectionCount(event)).isEqualTo(1)
      } finally {
        restarted.stop()
      }
    }
  }
}
