package com.finops.notification.internal

import com.finops.eventdelivery.ConsumerDatabaseProperties
import com.finops.eventdelivery.ConsumerListenerSettings
import com.finops.eventdelivery.Credentials
import com.finops.eventdelivery.EventQuarantine
import com.finops.eventdelivery.KafkaDeliveryTiming
import com.finops.eventdelivery.RecoveryMetrics
import com.finops.eventdelivery.RecoveryTiming
import com.finops.eventdelivery.TransferEventConsumer
import com.finops.eventdelivery.authenticatedKafkaSettings
import com.finops.eventdelivery.transferEventListener
import com.finops.eventdelivery.verifyKafkaConnection
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.InitializingBean
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.kafka.listener.KafkaMessageListenerContainer

private const val CONNECTION_TIMEOUT_MILLIS = 3_000L

@ConfigurationProperties("finops.notifications")
internal class NotificationSettings : InitializingBean {
  var bootstrapServers = ""
  var topic = ""
  var groupId = ""
  var securityProtocol = "SASL_SSL"
  var saslMechanism = "SCRAM-SHA-256"
  var consumer = Credentials()
  var database = ConsumerDatabaseProperties()
  var timing = KafkaDeliveryTiming()
  var retry = RecoveryTiming.consumption()

  override fun afterPropertiesSet() {
    require(listOf(bootstrapServers, topic, groupId).all { it.isNotBlank() }) {
      "Enabled Notifications requires explicit broker, topic, and group settings"
    }
    verifyKafkaConnection(bootstrapServers, securityProtocol, saslMechanism)
    consumer.verify()
    database.verify()
    require(timing.maxBlockMillis > 0 && timing.deliveryMillis > 0 && timing.shutdownMillis > 0)
    retry.verify()
  }

  fun listenerSettings() = ConsumerListenerSettings(
    topic,
    groupId,
    authenticatedKafkaSettings(bootstrapServers, securityProtocol, saslMechanism, consumer),
    timing,
    retry,
  )
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = ["finops.notifications.enabled"], havingValue = "true")
@EnableConfigurationProperties(NotificationSettings::class)
internal class NotificationsConfiguration {
  @Bean
  fun notificationDatabase(settings: NotificationSettings, environment: Environment): NotificationDatabase {
    require(settings.groupId != environment.getProperty("finops.kafka.group-id")) {
      "Notifications must use a separate Kafka group"
    }
    val transferTopic = environment.getProperty("finops.kafka.topic")
    require(transferTopic.isNullOrBlank() || settings.topic == transferTopic) {
      "Notifications must read the configured transfer event topic"
    }
    require(
      listOf("finops.kafka.consumer.username", "finops.kafka.publisher.username").none {
        settings.consumer.username == environment.getProperty(it)
      },
    ) { "Notifications must use a separate Kafka principal" }
    require(
      listOf("finops.kafka.database.username", "spring.datasource.username").none {
        settings.database.username == environment.getProperty(it)
      },
    ) { "Notifications must use a separate PostgreSQL login" }
    return NotificationDatabase(settings.database)
  }

  @Bean
  fun notificationsListener(
    settings: NotificationSettings,
    database: NotificationDatabase,
    meters: ObjectProvider<MeterRegistry>,
  ): KafkaMessageListenerContainer<ByteArray, ByteArray> = transferEventListener(
    settings.listenerSettings(),
    database.quarantine,
    meters.ifAvailable,
    process = database.store::process,
  )

  @Bean
  fun notificationMetrics(database: NotificationDatabase) = database.metrics
}

internal class NotificationDatabase(database: ConsumerDatabaseProperties) : AutoCloseable {
  private val source = HikariDataSource(
    HikariConfig().apply {
      jdbcUrl = database.url
      username = database.username
      password = database.password
      poolName = "finops-notifications"
      maximumPoolSize = 2
      connectionTimeout = CONNECTION_TIMEOUT_MILLIS
    },
  )
  val store = NotificationStore(source)
  val quarantine = EventQuarantine(source, TransferEventConsumer.NOTIFICATIONS)
  val metrics = RecoveryMetrics(source, false, TransferEventConsumer.NOTIFICATIONS)

  override fun close() = source.close()
}
