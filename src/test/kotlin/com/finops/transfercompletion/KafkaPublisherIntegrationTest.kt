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
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.serialization.ByteArraySerializer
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
        val listener = completionListener(settings, process = store::process)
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

  @Test
  fun `unprovisioned topic pauses the publisher without parking or claiming the backlog`() {
    val settings = settings()
    settings.topic += "-unprovisioned"
    settings.timing.pollMillis = 25
    settings.timing.maxBlockMillis = 500
    val first = event(post())
    val waiting = event(post())
    KafkaOutboxPublisher(
      worker,
      settings,
      AuthenticatedKafka.producer(settings),
      Admin.create(settings.producerSettings()),
    ).use { publisher ->
      publisher.start()
      await("publisher paused after missing topic") { publisher.configurationPaused }
      assertThat(published(first)).isFalse()
      val state = jdbc.queryForMap(
        "select attempt_count, parked_reason from finops.outbox_event where event_id=?",
        first,
      )
      assertThat(state).containsEntry("attempt_count", 1L).containsEntry("parked_reason", null)
      assertThat(
        jdbc.queryForObject(
          "select attempt_count from finops.outbox_event where event_id=?",
          Long::class.java,
          waiting,
        ),
      ).isZero()
    }
  }

  @Test
  fun `broker interruption leaves a durable attempt and republishes only when eligible`() {
    val settings = settings()
    val transfer = post()
    val id = event(transfer)
    settings.timing.maxBlockMillis = 300
    AuthenticatedKafka.whileBrokerPaused {
      KafkaOutboxPublisher(worker, settings, AuthenticatedKafka.producer(settings)).use { publisher ->
        for ((index, targetSeconds) in listOf(30, 60, 120, 120).withIndex()) {
          assertThatThrownBy { publisher.publishOne() }.hasRootCauseInstanceOf(TimeoutException::class.java)
          assertThat(published(id)).isFalse()
          assertThat(
            jdbc.queryForObject(
              "select attempt_count from finops.outbox_event where event_id = ?",
              Long::class.java,
              id,
            ),
          ).isEqualTo(index + 1L)
          assertThat(
            scheduledDelay(id, settings.timing.leaseMillis),
          ).isBetween(targetSeconds * 0.8, targetSeconds * 1.2)
          assertThat(worker.claim(1, 1000)).isEmpty()
          expire(id)
        }
      }
    }
    KafkaOutboxPublisher(worker, settings, AuthenticatedKafka.producer(settings)).use { it.publishOne() }
    val delivered = records(settings, partition(transfer.id.value), 1).single()
    assertThat(TransferCompletedCodec.decode(delivered.key(), delivered.value()).eventId).isEqualTo(id)
    assertThat(published(id)).isTrue()
  }

  @Test
  fun `producer confirms an event-specific size failure and parks the current claim`() {
    val settings = settings()
    val id = event(post())
    val limited = KafkaProducer(
      settings.producerSettings() + (ProducerConfig.MAX_REQUEST_SIZE_CONFIG to 1),
      ByteArraySerializer(),
      ByteArraySerializer(),
    )
    KafkaOutboxPublisher(worker, settings, limited).use { it.publishOne() }
    assertThat(published(id)).isFalse()
    assertThat(
      jdbc.queryForObject(
        "select parked_reason from finops.outbox_event where event_id=?",
        String::class.java,
        id,
      ),
    ).isEqualTo("RECORD_TOO_LARGE")
    assertThat(worker.claim(1, 1000)).isEmpty()
  }

  private fun scheduledDelay(id: UUID, leaseMillis: Int): Double? = jdbc.queryForObject(
    """
    select extract(epoch from next_eligible_at - expires_at + ? * interval '1 millisecond')
    from finops.outbox_event where event_id = ?
    """.trimIndent(),
    Double::class.java,
    leaseMillis,
    id,
  )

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
    jdbc.update(
      "update finops.outbox_event set expires_at = clock_timestamp(), next_eligible_at = now() where event_id = ?",
      id,
    )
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
