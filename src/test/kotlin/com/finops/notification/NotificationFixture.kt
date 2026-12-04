package com.finops.notification

import com.finops.eventdelivery.ConsumerDatabaseProperties
import com.finops.eventdelivery.Credentials
import com.finops.eventdelivery.KafkaDeliveryProperties
import com.finops.eventdelivery.TransferCompletedV1
import com.finops.eventdelivery.transferEventListener
import com.finops.notification.internal.NotificationDatabase
import com.finops.notification.internal.NotificationSettings
import com.finops.notification.internal.NotificationStore
import com.finops.transfercompletion.AuthenticatedKafka
import com.finops.transfercompletion.KafkaDeliveryFixture
import io.micrometer.core.instrument.MeterRegistry
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.TimeUnit.SECONDS
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.common.TopicPartition
import org.springframework.kafka.listener.KafkaMessageListenerContainer

internal data class NotificationEnvironment(val completion: KafkaDeliveryProperties, val settings: NotificationSettings)

internal const val NOTIFICATION_RUNTIME = "notifications_test"
internal const val NOTIFICATION_REPLAY = "notifications_test_replay"
internal const val NOTIFICATION_DIAGNOSTIC = "notifications_test_diagnostic"
internal const val NOTIFICATION_TEST_PASSWORD = "notification-test-synthetic"

internal abstract class NotificationFixture : KafkaDeliveryFixture() {
  protected fun environment() = notificationEnvironment(settings())

  protected fun notificationEnvironment(completion: KafkaDeliveryProperties): NotificationEnvironment {
    grantNotifications()
    val notification = NotificationSettings().apply {
      bootstrapServers = completion.bootstrapServers
      securityProtocol = completion.securityProtocol
      saslMechanism = completion.saslMechanism
      consumer = Credentials("notifications", "test-notifications")
      topic = completion.topic
      groupId = "notification-${completion.groupId}"
      database = ConsumerDatabaseProperties(completion.database.url, NOTIFICATION_RUNTIME, NOTIFICATION_TEST_PASSWORD)
      afterPropertiesSet()
    }
    AuthenticatedKafka.authorizeNotifications(notification.topic, notification.groupId)
    return NotificationEnvironment(completion, notification)
  }

  private fun grantNotifications() {
    val roles = mapOf(
      "runtime_role" to NOTIFICATION_RUNTIME,
      "replay_role" to NOTIFICATION_REPLAY,
      "diagnostic_role" to NOTIFICATION_DIAGNOSTIC,
    )
    for (role in roles.values) {
      jdbc.execute(
        """
        do $$ begin
          if not exists (select 1 from pg_roles where rolname = '$role') then
            create role $role login password '$NOTIFICATION_TEST_PASSWORD';
          end if;
        end $$;
        """.trimIndent(),
      )
    }
    val script = java.nio.file.Files.readAllLines(java.nio.file.Path.of("scripts/grant-notifications.sql"))
      .filterNot { it.startsWith("\\") }.joinToString("\n")
    jdbc.execute(roles.entries.fold(script) { sql, (name, role) -> sql.replace(":\"$name\"", role) })
  }

  protected fun connection(env: NotificationEnvironment, role: String = NOTIFICATION_RUNTIME): Connection =
    DriverManager.getConnection(env.settings.database.url, role, NOTIFICATION_TEST_PASSWORD)

  protected fun notifyListener(
    env: NotificationEnvironment,
    database: NotificationDatabase,
    meters: MeterRegistry? = null,
    after: (ConsumerRecord<ByteArray, ByteArray>) -> Unit = {},
    process: (TransferCompletedV1) -> Unit = database.store::process,
  ) = transferEventListener(
    env.settings.listenerSettings(),
    database.quarantine,
    meters,
    after,
    process,
  )

  protected fun <T> running(listener: KafkaMessageListenerContainer<ByteArray, ByteArray>, action: () -> T): T {
    listener.start()
    return try {
      action()
    } finally {
      listener.stop()
    }
  }

  protected fun offset(env: NotificationEnvironment, partition: Int = 0): Long? = AuthenticatedKafka.admin().use {
    it.listConsumerGroupOffsets(env.settings.groupId).partitionsToOffsetAndMetadata()
      .get(5, SECONDS)[TopicPartition(env.settings.topic, partition)]?.offset()
  }

  protected fun effect(event: TransferCompletedV1) = observer.jdbc.queryForList(
    "select * from finops_notifications.notification where transfer_id = ?",
    event.transferId,
  ).singleOrNull()

  protected fun receipt(event: TransferCompletedV1) = observer.jdbc.queryForObject(
    "select count(*) from finops_notifications.consumer_receipt where event_id = ?",
    Int::class.java,
    event.eventId,
  )

  protected fun quarantine(env: NotificationEnvironment) = observer.jdbc.queryForList(
    "select * from finops_notifications.quarantine where topic_name = ? order by quarantine_id",
    env.settings.topic,
  )

  protected fun audit(entry: Long) = observer.jdbc.queryForList(
    "select * from finops_notifications.replay_audit where quarantine_id = ? order by started_at",
    entry,
  )

  protected fun <T> withNotification(env: NotificationEnvironment, action: (NotificationStore) -> T): T =
    NotificationDatabase(env.settings.database).use { action(it.store) }
}
