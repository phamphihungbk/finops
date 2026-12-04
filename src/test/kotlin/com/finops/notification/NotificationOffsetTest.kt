package com.finops.notification

import com.finops.eventdelivery.RecoveryTiming
import com.finops.notification.internal.NotificationDatabase
import com.finops.transfercompletion.AuthenticatedKafka
import com.finops.transfercompletion.internal.completionListener
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.apache.kafka.clients.admin.MemberToRemove
import org.apache.kafka.clients.admin.RecordsToDelete
import org.apache.kafka.clients.admin.RemoveMembersFromConsumerGroupOptions
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class NotificationOffsetTest : NotificationFixture() {
  @Test
  fun `NT-15 NT-16 initial offset is the earliest retained and a valid restart position does not move on assignment`() {
    val env = environment()
    val discarded = newEvent()
    val retained = newEvent()
    send(env.completion, discarded, partition = 0)
    send(env.completion, retained, partition = 0)
    val part = TopicPartition(env.settings.topic, 0)
    AuthenticatedKafka.admin().use {
      it.deleteRecords(mapOf(part to RecordsToDelete.beforeOffset(1))).all().get(10, SECONDS)
    }
    NotificationDatabase(env.settings.database).use { database ->
      running(notifyListener(env, database)) {
        await("retained position committed") { offset(env) == 2L }
        assertThat(effect(discarded)).isNull()
        assertThat(effect(retained)).isNotNull()
      }
      val calls = AtomicInteger()
      val next = notifyListener(env, database) {
        calls.incrementAndGet()
        database.store.process(it)
      }
      running(next) {
        await("restart assignment") { next.assignedPartitions?.size == 2 }
        assertThat(offset(env)).isEqualTo(2L)
        assertThat(offset(env, 1)).isNull()
        val new = newEvent()
        send(env.completion, new, partition = 0)
        await("new event after restart") { offset(env) == 3L }
        assertThat(calls.get()).isEqualTo(1)
      }
    }
  }

  @Test
  fun `NT-17 a known offset gap leaves a healthy partition and the completion group running`() {
    val env = environment()
    val blocked = newEvent()
    val healthy = newEvent()
    send(env.completion, blocked, partition = 0)
    send(env.completion, healthy, partition = 1)
    val target = TopicPartition(env.settings.topic, 0)
    AuthenticatedKafka.admin().use {
      it.alterConsumerGroupOffsets(env.settings.groupId, mapOf(target to OffsetAndMetadata(9))).all().get(10, SECONDS)
    }
    withDatabase(env.completion) { completion ->
      running(completionListener(env.completion, process = completion::process)) {
        NotificationDatabase(env.settings.database).use { database ->
          running(notifyListener(env, database)) {
            await("healthy consumers progressed") { offset(env, 1) == 1L && groupOffset(env.completion, 0) == 1L }
            assertThat(effect(blocked)).isNull()
            assertThat(projectionCount(blocked)).isEqualTo(1)
            assertThat(offset(env)).isEqualTo(9L)
          }
        }
      }
    }
  }

  @Test
  fun `NT-18 a PostgreSQL failure before effect commit rolls back the receipt and retries`() {
    val env = environment()
    val event = newEvent()
    jdbc.execute(
      """
      create function finops_notifications.test_effect_failure() returns trigger language plpgsql as $$
      begin raise exception 'test precommit failure' using errcode = '40001'; end $$;
      create trigger test_effect_failure before insert on finops_notifications.notification
        for each row execute function finops_notifications.test_effect_failure();
      """.trimIndent(),
    )
    try {
      send(env.completion, event, partition = 0)
      NotificationDatabase(env.settings.database).use { database ->
        val failed = CountDownLatch(1)
        val listener = notifyListener(env, database) {
          try {
            database.store.process(it)
          } catch (failure: org.springframework.dao.DataAccessException) {
            failed.countDown()
            throw failure
          }
        }
        running(listener) {
          check(failed.await(10, SECONDS))
          assertThat(effect(event)).isNull()
          assertThat(receipt(event)).isZero()
          assertThat(offset(env)).isNull()
          removeFault("notification", "test_effect_failure")
          await("retried effect committed") { offset(env) == 1L }
          assertThat(receipt(event)).isEqualTo(1)
          assertThat(effect(event)).isNotNull()
        }
      }
    } finally {
      removeFault("notification", "test_effect_failure")
    }
  }

  @Test
  fun `NT-19 NT-23 loss after database commit and before acknowledgment replays one effect across owners`() {
    val env = environment()
    val event = newEvent()
    send(env.completion, event, partition = 0)
    val firstCommit = CountDownLatch(1)
    val release = CountDownLatch(1)
    NotificationDatabase(env.settings.database).use { database ->
      val old = notifyListener(env, database, after = {
        firstCommit.countDown()
        check(release.await(20, SECONDS))
      })
      old.staticMember("notification-first")
      old.start()
      try {
        check(firstCommit.await(10, SECONDS))
        val saved = checkNotNull(effect(event))
        assertThat(offset(env)).isNull()
        removeMember(env, "notification-first")
        running(notifyListener(env, database)) {
          await("new owner acknowledged exact duplicate") { offset(env) == 1L }
          assertThat(effect(event)).isEqualTo(saved)
          assertThat(receipt(event)).isEqualTo(1)
        }
      } finally {
        release.countDown()
        old.stop()
      }
    }
  }

  @Test
  fun `NT-20 a failing partition probes after its burst and leaves the healthy partition processing`() {
    val env = environment()
    env.settings.retry = RecoveryTiming(firstMillis = 30, secondMillis = 45, probeMillis = 500)
    val blocked = newEvent()
    val healthy = newEvent()
    send(env.completion, blocked, partition = 0)
    send(env.completion, healthy, partition = 1)
    val recover = AtomicBoolean()
    val attempts = AtomicInteger()
    NotificationDatabase(env.settings.database).use { database ->
      running(
        notifyListener(env, database) {
          if (it == blocked) {
            attempts.incrementAndGet()
            if (!recover.get()) throw SQLException("test transient outage", "08006")
          }
          database.store.process(it)
        },
      ) {
        await("slow probe and healthy partition") { attempts.get() >= 4 && offset(env, 1) == 1L }
        assertThat(offset(env)).isNull()
        assertThat(quarantine(env)).isEmpty()
        recover.set(true)
        await("blocked partition recovers") { offset(env) == 1L }
        assertThat(effect(blocked)).isNotNull()
      }
    }
  }

  @Test
  fun `NT-21 a new owner starts a fresh retry after reassignment`() {
    val env = environment()
    val event = newEvent()
    send(env.completion, event, partition = 0)
    val entered = CountDownLatch(1)
    NotificationDatabase(env.settings.database).use { database ->
      val old = notifyListener(env, database) {
        entered.countDown()
        throw SQLException("test transient outage", "08006")
      }
      old.staticMember("notification-backoff")
      running(old) {
        check(entered.await(10, SECONDS))
        await("old owner blocked") { old.isPartitionPaused(TopicPartition(env.settings.topic, 0)) }
        assertThat(offset(env)).isNull()
        removeMember(env, "notification-backoff")
        running(notifyListener(env, database)) {
          await("replacement owner committed") { offset(env) == 1L }
          assertThat(effect(event)).isNotNull()
        }
      }
    }
  }

  @Test
  fun `NT-22 denied database processing stays blocked without quarantining the record`() {
    val env = environment()
    val event = newEvent()
    send(env.completion, event, partition = 0)
    val denied = CountDownLatch(1)
    NotificationDatabase(env.settings.database).use { database ->
      running(
        notifyListener(env, database) {
          denied.countDown()
          throw SQLException("test authorization failure", "42501")
        },
      ) {
        check(denied.await(10, SECONDS))
        assertThat(quarantine(env)).isEmpty()
        assertThat(offset(env)).isNull()
        assertThat(effect(event)).isNull()
      }
    }
  }

  private fun removeFault(table: String, name: String) {
    jdbc.execute(
      "drop trigger if exists $name on finops_notifications.$table; " +
        "drop function if exists finops_notifications.$name()",
    )
  }

  private fun org.springframework.kafka.listener.KafkaMessageListenerContainer<ByteArray, ByteArray>.staticMember(
    id: String,
  ) {
    containerProperties.kafkaConsumerProperties[ConsumerConfig.GROUP_INSTANCE_ID_CONFIG] = id
  }

  private fun removeMember(env: NotificationEnvironment, member: String) {
    AuthenticatedKafka.admin().use {
      it.removeMembersFromConsumerGroup(
        env.settings.groupId,
        RemoveMembersFromConsumerGroupOptions(listOf(MemberToRemove(member))),
      ).all().get(10, SECONDS)
    }
  }
}
