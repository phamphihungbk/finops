package com.finops.transfercompletion.internal

import com.finops.eventdelivery.ConsumerListenerSettings
import com.finops.eventdelivery.EventQuarantine
import com.finops.eventdelivery.KafkaDeliveryProperties
import com.finops.eventdelivery.RecoveryMetrics
import com.finops.eventdelivery.TransferCompletedV1
import com.finops.eventdelivery.transferEventListener
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.micrometer.core.instrument.MeterRegistry
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.kafka.listener.KafkaMessageListenerContainer

private const val CONSUMER_CONNECTION_TIMEOUT_MILLIS = 3_000L

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = ["finops.kafka.enabled"], havingValue = "true")
@EnableConfigurationProperties(KafkaDeliveryProperties::class)
internal class TransferCompletionConfiguration {
  @Bean
  fun completionDatabase(settings: KafkaDeliveryProperties): CompletionDatabase = CompletionDatabase(settings)

  @Bean
  fun transferCompletionListener(
    settings: KafkaDeliveryProperties,
    completionDatabase: CompletionDatabase,
    meters: ObjectProvider<MeterRegistry>,
  ): KafkaMessageListenerContainer<ByteArray, ByteArray> = completionListener(
    settings,
    completionDatabase.quarantine,
    meters.ifAvailable,
    process = completionDatabase.store::process,
  )

  @Bean
  fun completionRecoveryMetrics(completionDatabase: CompletionDatabase) = completionDatabase.recoveryMetrics
}

internal class CompletionDatabase(settings: KafkaDeliveryProperties) : AutoCloseable {
  private val source = HikariDataSource(
    HikariConfig().apply {
      jdbcUrl = settings.database.url
      username = settings.database.username
      password = settings.database.password
      poolName = "finops-transfer-completion"
      maximumPoolSize = 2
      connectionTimeout = CONSUMER_CONNECTION_TIMEOUT_MILLIS
    },
  )
  val store = TransferCompletionStore(source)
  val quarantine = completionQuarantine(source)
  val recoveryMetrics = RecoveryMetrics(source, false)

  override fun close() = source.close()
}

internal fun completionListener(
  settings: KafkaDeliveryProperties,
  quarantine: EventQuarantine = completionQuarantine(
    DriverManagerDataSource(settings.database.url, settings.database.username, settings.database.password),
  ),
  meters: MeterRegistry? = null,
  afterProcessing: (ConsumerRecord<ByteArray, ByteArray>) -> Unit = {},
  process: (TransferCompletedV1) -> Unit,
): KafkaMessageListenerContainer<ByteArray, ByteArray> = transferEventListener(
  ConsumerListenerSettings(
    settings.topic,
    settings.groupId,
    settings.consumerSettings(),
    settings.timing,
    settings.consumerRetry,
  ),
  quarantine,
  meters,
  afterProcessing,
  process,
)
