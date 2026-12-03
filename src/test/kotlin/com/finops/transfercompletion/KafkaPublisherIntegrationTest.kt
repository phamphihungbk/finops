package com.finops.transfercompletion

import com.finops.eventdelivery.KafkaDeliveryProperties
import com.finops.eventdelivery.TransferCompletedCodec
import com.finops.outbox.internal.KafkaOutboxPublisher
import com.finops.outbox.internal.OutboxWorker
import com.finops.transfercompletion.internal.completionListener
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit.SECONDS
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.utils.Utils
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

internal class KafkaPublisherIntegrationTest : KafkaDeliveryFixture() {
  @Autowired
  private lateinit var worker: OutboxWorker

  @Test
  fun `broker acceptance followed by DB failure recovers the same event and partition after expiry`() {
    val settings = settings()
    val transfer = post()
    val id = event(transfer)
    val partition = partition(transfer.id.value)
    val publisher = KafkaOutboxPublisher(worker, settings, AuthenticatedKafka.producer(settings))
    publisher.use {
      rejectPublication {
        assertThatThrownBy { publisher.publishOne() }.hasStackTraceContaining("Publication fault")
      }
      assertThat(published(id)).isFalse()
      val first = records(settings, partition, 1).single()
      assertThat(first.value().toString(Charsets.UTF_8)).contains("\"occurredAt\":\"${transfer.completedAt}\"")
      val decoded = TransferCompletedCodec.decode(first.key(), first.value())
      assertThat(decoded.eventId).isEqualTo(id)
      assertThat(decoded.transferId).isEqualTo(transfer.id.value)
      assertThat(decoded.occurredAt).isEqualTo(transfer.completedAt)
      assertThat(first.value()).isEqualTo(TransferCompletedCodec.encode(decoded))
      expire(id)
      publisher.publishOne()
      val repeated = records(settings, partition, 2)
      assertThat(repeated.map { TransferCompletedCodec.decode(it.key(), it.value()) }).containsExactly(decoded, decoded)
      assertThat(published(id)).isTrue()
      assertThat(worker.claim(1, 1000)).isEmpty()
      withDatabase(settings) { store ->
        val listener = completionListener(settings, store::process)
        listener.start()
        try {
          await("both Kafka duplicates processed") { groupOffset(settings, partition) == 2L }
          assertThat(receiptCount(decoded)).isEqualTo(1)
          assertThat(projectionCount(decoded)).isEqualTo(1)
        } finally {
          listener.stop()
        }
      }
    }
  }

  @Test
  fun `broker confirmation after lease expiry leaves publication recoverable`() {
    val settings = settings()
    val transfer = post()
    val id = event(transfer)
    val delegate = AuthenticatedKafka.producer(settings)
    val late = object : Producer<ByteArray, ByteArray> by delegate {
      override fun send(record: ProducerRecord<ByteArray, ByteArray>): Future<RecordMetadata> {
        val sent = delegate.send(record)
        sent.get(10, SECONDS)
        expire(id)
        return sent
      }
    }
    KafkaOutboxPublisher(worker, settings, late).use { it.publishOne() }
    assertThat(records(settings, partition(transfer.id.value), 1)).hasSize(1)
    assertThat(published(id)).isFalse()
    assertThat(worker.claim(1, 1000).single().event.eventId).isEqualTo(id)
  }

  @Test
  fun `missing topic does not create it or acknowledge the leased event`() {
    val settings = settings()
    settings.topic = "${settings.topic}-missing"
    val id = event(post())
    KafkaOutboxPublisher(worker, settings, AuthenticatedKafka.producer(settings)).use { publisher ->
      assertThatThrownBy { publisher.publishOne() }.isInstanceOf(Exception::class.java)
    }
    assertThat(published(id)).isFalse()
    AuthenticatedKafka.admin().use {
      assertThat(it.listTopics().names().get(10, SECONDS)).doesNotContain(settings.topic)
    }
  }

  @Test
  fun `competing publishers can append to the same partition in reverse claim order`() {
    val settings = settings()
    val first = post()
    val second = generateSequence { post() }.take(30).first { partition(it.id.value) == partition(first.id.value) }
    jdbc.update(
      """
      update finops.outbox_event set published_at = clock_timestamp()
      where published_at is null and event_id not in (?, ?)
      """.trimIndent(),
      event(first),
      event(second),
    )
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val delegate = AuthenticatedKafka.producer(settings)
    val delayed = object : Producer<ByteArray, ByteArray> by delegate {
      override fun send(record: ProducerRecord<ByteArray, ByteArray>): Future<RecordMetadata> {
        val id = TransferCompletedCodec.decode(record.key(), record.value()).eventId
        assertThat(id).isEqualTo(event(first))
        assertThat(
          observer.jdbc.queryForObject(
            "select lease_token is not null from finops.outbox_event where event_id = ?",
            Boolean::class.java,
            id,
          ),
        ).isTrue()
        entered.countDown()
        check(release.await(10, SECONDS))
        return delegate.send(record)
      }
    }
    publishConcurrently(settings, delayed, entered, release)
    val observed = records(settings, partition(first.id.value), 2)
    assertThat(observed.map { TransferCompletedCodec.decode(it.key(), it.value()).transferId })
      .containsExactly(second.id.value, first.id.value)
    assertThat(observed.map { it.offset() }).containsExactly(0L, 1L)
    assertConsumerOrder(settings, partition(first.id.value), listOf(second.id.value, first.id.value))
  }

  private fun assertConsumerOrder(settings: KafkaDeliveryProperties, partition: Int, expected: List<UUID>) {
    val applied = ConcurrentLinkedQueue<UUID>()
    withDatabase(settings) { store ->
      val listener = completionListener(settings) { event ->
        store.process(event)
        applied.add(event.transferId)
      }
      listener.start()
      try {
        await("both reordered effects") { groupOffset(settings, partition) == 2L }
        assertThat(applied).containsExactlyElementsOf(expected)
      } finally {
        listener.stop()
      }
    }
  }

  private fun publishConcurrently(
    settings: KafkaDeliveryProperties,
    delayed: Producer<ByteArray, ByteArray>,
    entered: CountDownLatch,
    release: CountDownLatch,
  ) {
    KafkaOutboxPublisher(worker, settings, delayed).use { a ->
      KafkaOutboxPublisher(worker, settings, AuthenticatedKafka.producer(settings)).use { b ->
        runOverlappingPublishes(a, b, entered, release)
      }
    }
  }

  private fun runOverlappingPublishes(
    first: KafkaOutboxPublisher,
    second: KafkaOutboxPublisher,
    entered: CountDownLatch,
    release: CountDownLatch,
  ) {
    Executors.newSingleThreadExecutor().use { threads ->
      val pending = threads.submit { first.publishOne() }
      try {
        check(entered.await(10, SECONDS))
        second.publishOne()
      } finally {
        release.countDown()
      }
      pending.get(10, SECONDS)
    }
  }

  private fun partition(id: UUID): Int = Utils.toPositive(Utils.murmur2(id.toString().toByteArray())) % 2

  private fun expire(id: UUID) {
    jdbc.update("update finops.outbox_event set expires_at = clock_timestamp() where event_id = ?", id)
  }

  private fun rejectPublication(action: () -> Unit) {
    jdbc.execute(
      """
      create function finops.test_delivery_fault() returns trigger language plpgsql as $$
      begin
        if new.published_at is not null then
          raise exception 'Publication fault';
        end if;
        return new;
      end;
      $$;
      create constraint trigger test_delivery_fault after update on finops.outbox_event
        deferrable initially deferred for each row execute function finops.test_delivery_fault();
      """.trimIndent(),
    )
    try {
      action()
    } finally {
      jdbc.execute(
        "drop trigger test_delivery_fault on finops.outbox_event; drop function finops.test_delivery_fault()",
      )
    }
  }
}
