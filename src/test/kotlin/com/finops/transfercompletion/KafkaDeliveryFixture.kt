package com.finops.transfercompletion

import com.finops.eventdelivery.ConsumerDatabaseProperties
import com.finops.eventdelivery.KafkaDeliveryProperties
import com.finops.eventdelivery.TransferCompletedCodec
import com.finops.eventdelivery.TransferCompletedV1
import com.finops.outbox.OutboxFixture
import com.finops.transfercompletion.internal.CompletionDatabase
import com.finops.transfercompletion.internal.TransferCompletionStore
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit.SECONDS
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.TopicPartition
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails

internal abstract class KafkaDeliveryFixture : OutboxFixture() {
  @Autowired
  private lateinit var connection: JdbcConnectionDetails

  protected fun settings(): KafkaDeliveryProperties {
    jdbc.execute(
      """
      do $$ begin
        if not exists (select 1 from pg_roles where rolname = 'completion_test') then
          create role completion_test login password 'completion-test';
        end if;
      end $$;
      """.trimIndent(),
    )
    val grant = Files.readString(Path.of("scripts/grant-transfer-completion-runtime.sql"))
      .lineSequence().filterNot { it.startsWith("\\") }.joinToString("\n")
      .replace(":\"runtime_role\"", "completion_test")
    jdbc.execute(grant)
    return AuthenticatedKafka.configure(
      ConsumerDatabaseProperties(connection.jdbcUrl, "completion_test", "completion-test"),
    )
  }

  protected fun published(eventId: UUID): Boolean = checkNotNull(
    observer.jdbc.queryForObject(
      "select published_at is not null from finops.outbox_event where event_id = ?",
      Boolean::class.java,
      eventId,
    ),
  )

  protected fun newEvent(): TransferCompletedV1 =
    TransferCompletedV1(UUID.randomUUID(), UUID.randomUUID(), Instant.parse("2026-12-03T11:00:00.123456Z"))

  protected fun send(
    settings: KafkaDeliveryProperties,
    event: TransferCompletedV1,
    value: ByteArray = TransferCompletedCodec.encode(event),
    key: ByteArray? = event.transferId.toString().toByteArray(),
    partition: Int? = null,
  ): RecordMetadata = AuthenticatedKafka.producer(settings).use {
    it.send(ProducerRecord(settings.topic, partition, key, value)).get(12, SECONDS)
  }

  protected fun records(
    settings: KafkaDeliveryProperties,
    partition: Int,
    expected: Int,
  ): List<ConsumerRecord<ByteArray, ByteArray>> = AuthenticatedKafka.reader(settings).use { consumer ->
    val topicPartition = TopicPartition(settings.topic, partition)
    consumer.assign(listOf(topicPartition))
    consumer.seekToBeginning(listOf(topicPartition))
    val result = mutableListOf<ConsumerRecord<ByteArray, ByteArray>>()
    await("broker records") {
      result += consumer.poll(Duration.ofMillis(100)).records(topicPartition)
      result.size >= expected
    }
    result
  }

  protected fun groupOffset(settings: KafkaDeliveryProperties, partition: Int): Long? = AuthenticatedKafka.admin().use {
    it.listConsumerGroupOffsets(settings.groupId).partitionsToOffsetAndMetadata()
      .get(5, SECONDS)[TopicPartition(settings.topic, partition)]?.offset()
  }

  protected fun logEnd(settings: KafkaDeliveryProperties, partition: Int): Long {
    val key = TopicPartition(settings.topic, partition)
    return AuthenticatedKafka.admin().use {
      it.listOffsets(mapOf(key to OffsetSpec.latest())).all().get(5, SECONDS).getValue(key).offset()
    }
  }

  protected fun withDatabase(settings: KafkaDeliveryProperties, action: (TransferCompletionStore) -> Unit) =
    CompletionDatabase(settings).use { action(it.store) }

  protected fun quarantineCount(settings: KafkaDeliveryProperties): Int? = jdbc.queryForObject(
    "select count(*) from finops_delivery.quarantine where topic_name = ?",
    Int::class.java,
    settings.topic,
  )

  protected fun receiptCount(event: TransferCompletedV1): Int? = jdbc.queryForObject(
    "select count(*) from finops_delivery.consumer_receipt where event_id = ?",
    Int::class.java,
    event.eventId,
  )

  protected fun projectionCount(event: TransferCompletedV1): Int? = jdbc.queryForObject(
    "select count(*) from finops_delivery.transfer_completion where transfer_id = ?",
    Int::class.java,
    event.transferId,
  )

  protected fun await(label: String, condition: () -> Boolean) {
    val deadline = System.nanoTime() + SECONDS.toNanos(20)
    while (System.nanoTime() < deadline) {
      if (condition()) return
      Thread.sleep(25)
    }
    error("Timed out waiting for $label")
  }
}
