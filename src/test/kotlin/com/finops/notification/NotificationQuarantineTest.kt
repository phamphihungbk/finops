package com.finops.notification

import com.finops.eventdelivery.RecoveryTiming
import com.finops.eventoperator.runRecoveryCli
import com.finops.notification.internal.NotificationDatabase
import com.finops.transfercompletion.AuthenticatedKafka
import com.finops.transfercompletion.internal.completionListener
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

internal class NotificationQuarantineTest : NotificationFixture() {
  @Test
  fun `NT-25 quarantine database failure keeps the source offset pending until persistence recovers`() {
    val env = environment()
    env.settings.retry = RecoveryTiming(80, 120, 200)
    val event = newEvent()
    installQuarantineFault()
    try {
      send(env.completion, event, value = byteArrayOf(123), partition = 0)
      NotificationDatabase(env.settings.database).use { database ->
        running(notifyListener(env, database)) {
          await("PostgreSQL quarantine insert was attempted") {
            jdbc.queryForObject(
              "select is_called from finops_notifications.test_quarantine_attempt",
              Boolean::class.java,
            ) ==
              true
          }
          assertThat(offset(env)).isNull()
          assertThat(quarantine(env)).isEmpty()
          jdbc.execute("drop trigger test_quarantine_fault on finops_notifications.quarantine")
          await("durable quarantine acknowledged") { offset(env) == 1L }
          assertThat(quarantine(env)).hasSize(1)
        }
      }
    } finally {
      jdbc.execute(
        """
        drop trigger if exists test_quarantine_fault on finops_notifications.quarantine;
        drop function finops_notifications.test_quarantine_fault();
        drop sequence finops_notifications.test_quarantine_attempt;
        """.trimIndent(),
      )
    }
  }

  @Test
  fun `NT-24 NT-26 committed quarantine survives interrupted acknowledgment and is reused by original bytes`() {
    val env = environment()
    val event = newEvent()
    send(env.completion, event, value = byteArrayOf(123), partition = 0)
    val committed = CountDownLatch(1)
    NotificationDatabase(env.settings.database).use { database ->
      running(
        notifyListener(env, database, after = {
          committed.countDown()
          error("test failure after quarantine commit and before acknowledgment")
        }),
      ) {
        check(committed.await(10, SECONDS))
        assertThat(quarantine(env)).hasSize(1)
        assertThat(offset(env)).isNull()
      }
      val saved = quarantine(env).single()
      running(notifyListener(env, database)) {
        await("matching quarantine acknowledged by successor") { offset(env) == 1L }
        assertThat(quarantine(env).single()["quarantine_id"]).isEqualTo(saved["quarantine_id"])
        assertThat(effect(event)).isNull()
      }
    }
  }

  @Test
  fun `NT-27 mismatched source bytes retain quarantine and block only the affected partition`() {
    val env = environment()
    val event = newEvent()
    val healthy = newEvent()
    send(env.completion, event, partition = 0)
    send(env.completion, healthy, partition = 1)
    val topic = sourceIdentity(env)
    connection(env).use { role ->
      val sql = JdbcTemplate(SingleConnectionDataSource(role, true))
      sql.queryForObject(
        "select finops_notifications.quarantine_record('notifications', ?, ?, ?, 0, 0, ?, ?, 'INVALID_RECORD')",
        String::class.java,
        topic.first,
        topic.second,
        env.settings.topic,
        byteArrayOf(1),
        byteArrayOf(2),
      )
    }
    val meters = SimpleMeterRegistry()
    try {
      NotificationDatabase(env.settings.database).use { database ->
        running(notifyListener(env, database, meters)) {
          await("mismatch blocked one partition") {
            meters.get("finops.kafka.notifications.blocked.partitions").gauge().value() == 1.0 && offset(env, 1) == 1L
          }
          assertThat(quarantine(env).single()["original_value"] as ByteArray).containsExactly(2)
          assertThat(offset(env)).isNull()
          assertThat(effect(event)).isNull()
        }
      }
    } finally {
      meters.close()
    }
  }

  @Test
  fun `NT-28 both consumers own independent durable quarantine for the same Kafka coordinates`() {
    val env = environment()
    send(env.completion, newEvent(), value = byteArrayOf(123), partition = 0)
    withDatabase(env.completion) { store ->
      running(completionListener(env.completion, process = store::process)) {
        NotificationDatabase(env.settings.database).use { database ->
          running(notifyListener(env, database)) {
            await("both independent quarantine commits") { offset(env) == 1L && groupOffset(env.completion, 0) == 1L }
            assertThat(quarantine(env)).hasSize(1)
            assertThat(quarantineCount(env.completion)).isEqualTo(1)
            assertThat(quarantine(env).single()["resolved_at"]).isNull()
          }
        }
      }
    }
  }

  @Test
  fun `NT-36 NT-37 CLI reports Notifications offset gap without mutating either group`() {
    val env = environment()
    val target = TopicPartition(env.settings.topic, 0)
    send(env.completion, newEvent(), partition = 0)
    AuthenticatedKafka.admin().use {
      assertThat(
        it.listOffsets(mapOf(target to OffsetSpec.latest())).all().get(5, SECONDS)[target]?.offset(),
      ).isEqualTo(1L)
      it.alterConsumerGroupOffsets(env.settings.groupId, mapOf(target to OffsetAndMetadata(8))).all().get(5, SECONDS)
      it.alterConsumerGroupOffsets(env.completion.groupId, mapOf(target to OffsetAndMetadata(1))).all().get(5, SECONDS)
    }
    val output = captureCli {
      runRecoveryCli(
        listOf("inspect", "notification-offsets"),
        mapOf(
          "FINOPS_NOTIFICATION_BROKERS" to env.settings.bootstrapServers,
          "FINOPS_NOTIFICATION_TOPIC" to env.settings.topic,
          "FINOPS_NOTIFICATION_GROUP" to env.settings.groupId,
          "FINOPS_DIAGNOSTIC_SECURITY_PROTOCOL" to env.settings.securityProtocol,
          "FINOPS_DIAGNOSTIC_SASL_MECHANISM" to env.settings.saslMechanism,
          "FINOPS_DIAGNOSTIC_KAFKA_USER" to "admin",
          "FINOPS_DIAGNOSTIC_KAFKA_PASSWORD" to "test-admin",
        ),
      )
    }
    assertThat(output).contains("committed=8", "gap=true")
    assertThat(offset(env)).isEqualTo(8L)
    assertThat(groupOffset(env.completion, 0)).isEqualTo(1L)
  }

  private fun installQuarantineFault() {
    jdbc.execute(
      """
      create sequence finops_notifications.test_quarantine_attempt;
      create function finops_notifications.test_quarantine_fault() returns trigger language plpgsql as $$
      begin
        perform nextval('finops_notifications.test_quarantine_attempt');
        raise exception 'test quarantine outage' using errcode = '40001';
      end $$;
      create trigger test_quarantine_fault before insert on finops_notifications.quarantine
        for each row execute function finops_notifications.test_quarantine_fault();
      """.trimIndent(),
    )
  }

  private fun sourceIdentity(env: NotificationEnvironment): Pair<String, String> = AuthenticatedKafka.admin().use {
    val cluster = it.describeCluster().clusterId().get(5, SECONDS)
    val topic = it.describeTopics(
      listOf(env.settings.topic),
    ).allTopicNames().get(5, SECONDS).getValue(env.settings.topic)
    cluster to topic.topicId().toString()
  }
}

internal fun captureCli(action: () -> Unit): String {
  val buffer = ByteArrayOutputStream()
  val original = System.out
  PrintStream(buffer).use {
    try {
      System.setOut(it)
      action()
    } finally {
      System.setOut(original)
    }
  }
  return buffer.toString(Charsets.UTF_8)
}
