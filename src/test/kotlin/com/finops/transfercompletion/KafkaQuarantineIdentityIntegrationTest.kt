package com.finops.transfercompletion

import com.finops.eventdelivery.KafkaDeliveryProperties
import com.finops.transfercompletion.internal.CompletionQuarantine
import com.finops.transfercompletion.internal.KafkaSource
import com.finops.transfercompletion.internal.completionListener
import java.sql.SQLException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.jdbc.datasource.DriverManagerDataSource

internal class KafkaQuarantineIdentityIntegrationTest : KafkaDeliveryFixture() {
  @Test
  fun `concurrent quarantine converges and different Kafka topic identities keep independent records`() {
    val settings = settings()
    val differentTopic = settings()
    val event = newEvent()
    val bytes = byteArrayOf(0x28)
    send(settings, event, bytes, key = null, partition = 0)
    send(differentTopic, event, bytes, key = null, partition = 0)
    val record = records(settings, 0, 1).single()
    val other = records(differentTopic, 0, 1).single()
    val source = sourceOf(settings)
    val otherSource = sourceOf(differentTopic)
    assertThat(record.offset()).isEqualTo(other.offset())
    assertThat(source.clusterId).isEqualTo(otherSource.clusterId)
    assertThat(source.topicId).isNotEqualTo(otherSource.topicId)
    val db = settings.database
    val quarantine = CompletionQuarantine(DriverManagerDataSource(db.url, db.username, db.password))
    val simultaneous = CyclicBarrier(2)
    Executors.newFixedThreadPool(2).use { pool ->
      val writers = List(2) {
        pool.submit {
          simultaneous.await(5, SECONDS)
          quarantine.consume(source, record) { error("Malformed payload reached the effect") }
        }
      }
      writers.forEach { it.get(10, SECONDS) }
    }
    quarantine.consume(otherSource, other) { error("Malformed payload reached the effect") }
    assertThat(quarantineCount(settings)).isEqualTo(1)
    assertThat(quarantineCount(differentTopic)).isEqualTo(1)
    val evidence = jdbc.queryForMap(
      "select cluster_id, topic_id, original_key, original_value from finops_delivery.quarantine where topic_name = ?",
      settings.topic,
    )
    assertThat(evidence).containsEntry("cluster_id", source.clusterId).containsEntry("topic_id", source.topicId)
    assertThat(evidence["original_key"]).isNull()
    assertThat(evidence["original_value"] as ByteArray).isEqualTo(bytes)
  }

  @Test
  fun `database authentication failure stays blocked while healthy partitions progress`() {
    val settings = settings()
    val blocked = newEvent()
    val healthy = newEvent()
    send(settings, blocked, partition = 0)
    send(settings, healthy, partition = 1)
    settings.consumerRetry.firstMillis = 50
    settings.consumerRetry.secondMillis = 100
    val attempts = AtomicInteger()
    withDatabase(settings) { store ->
      val listener = completionListener(settings) { event ->
        if (event == blocked) {
          attempts.incrementAndGet()
          throw CannotGetJdbcConnectionException("test login failure", SQLException("login denied", "28P01"))
        }
        store.process(event)
      }
      listener.start()
      try {
        val partition = TopicPartition(settings.topic, 0)
        await("healthy partition progressed across login denial") {
          attempts.get() > 0 && listener.isPartitionPaused(partition) && groupOffset(settings, 1) == 1L
        }
        assertThat(attempts.get()).isEqualTo(1)
        assertThat(groupOffset(settings, 0)).isNull()
        assertThat(quarantineCount(settings)).isZero()
      } finally {
        listener.stop()
      }
    }
  }

  private fun sourceOf(settings: KafkaDeliveryProperties): KafkaSource = AuthenticatedKafka.admin().use { admin ->
    val cluster = admin.describeCluster().clusterId().get(5, SECONDS)
    val topic = admin.describeTopics(listOf(settings.topic)).allTopicNames().get(5, SECONDS).getValue(settings.topic)
    KafkaSource(cluster, topic.topicId().toString())
  }
}
