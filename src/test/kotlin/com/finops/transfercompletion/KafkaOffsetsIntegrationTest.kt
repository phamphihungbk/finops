package com.finops.transfercompletion

import com.finops.transfercompletion.internal.completionListener
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import org.apache.kafka.clients.admin.MemberToRemove
import org.apache.kafka.clients.admin.RecordsToDelete
import org.apache.kafka.clients.admin.RemoveMembersFromConsumerGroupOptions
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class KafkaOffsetsIntegrationTest : KafkaDeliveryFixture() {
  @Test
  fun `assignment resumes valid positions including log end without committing missing offsets`() {
    val settings = settings()
    val event = newEvent()
    val metadata = send(settings, event)
    val partition = TopicPartition(settings.topic, metadata.partition())
    AuthenticatedKafka.admin().use {
      it.alterConsumerGroupOffsets(settings.groupId, mapOf(partition to OffsetAndMetadata(1))).all().get(10, SECONDS)
    }
    withDatabase(settings) { store ->
      val listener = completionListener(settings, store::process)
      listener.start()
      try {
        await("both partitions assigned") { listener.assignedPartitions?.size == 2 }
        assertThat(groupOffset(settings, 1 - metadata.partition())).isNull()
        assertThat(groupOffset(settings, metadata.partition())).isEqualTo(1L)
        assertThat(receiptCount(event)).isZero()
      } finally {
        listener.stop()
      }
    }
  }

  @Test
  fun `new groups start at earliest retained record and share the durable receipt`() {
    val settings = settings()
    val discarded = newEvent()
    val earliest = discarded.copy(eventId = UUID.randomUUID())
    val metadata = send(settings, discarded)
    send(settings, earliest)
    val partition = TopicPartition(settings.topic, metadata.partition())
    AuthenticatedKafka.admin().use {
      it.deleteRecords(mapOf(partition to RecordsToDelete.beforeOffset(1))).all().get(10, SECONDS)
    }
    withDatabase(settings) { store ->
      for (group in listOf(settings.groupId, "${settings.groupId}-replacement")) {
        settings.groupId = group
        val listener = completionListener(settings, store::process)
        listener.start()
        try {
          await("group reached the end of the retained log") { groupOffset(settings, metadata.partition()) == 2L }
          assertThat(receiptCount(discarded)).isZero()
          assertThat(receiptCount(earliest)).isEqualTo(1)
          assertThat(projectionCount(earliest)).isEqualTo(1)
        } finally {
          listener.stop()
        }
      }
    }
  }

  @Test
  fun `known out of range offset stops instead of resetting to earliest`() {
    val settings = settings()
    val event = newEvent()
    val metadata = send(settings, event)
    val partition = TopicPartition(settings.topic, metadata.partition())
    AuthenticatedKafka.admin().use {
      it.alterConsumerGroupOffsets(settings.groupId, mapOf(partition to OffsetAndMetadata(10))).all().get(10, SECONDS)
    }
    withDatabase(settings) { store ->
      val listener = completionListener(settings, store::process)
      listener.start()
      try {
        await("listener to stop on out-of-range offset") { !listener.isRunning }
        assertThat(receiptCount(event)).isZero()
        assertThat(groupOffset(settings, metadata.partition())).isEqualTo(10L)
      } finally {
        listener.stop()
      }
    }
  }

  @Test
  fun `rebalance after database commit and before offset commit redelivers without a second effect`() {
    val settings = settings()
    val event = newEvent()
    val metadata = send(settings, event)
    val committed = CountDownLatch(1)
    val release = CountDownLatch(1)
    withDatabase(settings) { store ->
      val first = completionListener(settings) { delivered ->
        store.process(delivered)
        committed.countDown()
        check(release.await(20, SECONDS))
      }
      val member = "first-test-member"
      first.containerProperties.kafkaConsumerProperties[ConsumerConfig.GROUP_INSTANCE_ID_CONFIG] = member
      val successor = completionListener(settings, store::process)
      first.start()
      try {
        check(committed.await(15, SECONDS)) { "First consumer did not commit" }
        assertThat(groupOffset(settings, metadata.partition())).isNull()
        AuthenticatedKafka.admin().use {
          it.removeMembersFromConsumerGroup(
            settings.groupId,
            RemoveMembersFromConsumerGroupOptions(listOf(MemberToRemove(member))),
          ).all().get(10, SECONDS)
        }
        successor.start()
        await("replacement owner committed the redelivery") { groupOffset(settings, metadata.partition()) == 1L }
        assertThat(receiptCount(event)).isEqualTo(1)
        assertThat(projectionCount(event)).isEqualTo(1)
      } finally {
        release.countDown()
        first.stop()
        successor.stop()
      }
    }
  }
}
