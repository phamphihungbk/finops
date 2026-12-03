package com.finops.transfercompletion.internal

import com.finops.eventdelivery.KafkaDeliveryProperties
import com.finops.eventdelivery.RecoveryMetrics
import com.finops.eventdelivery.TransferCompletedV1
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit.MILLISECONDS
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.Uuid
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.kafka.core.DefaultKafkaConsumerFactory
import org.springframework.kafka.listener.ContainerProperties
import org.springframework.kafka.listener.KafkaMessageListenerContainer
import org.springframework.kafka.listener.MessageListener

private const val CONSUMER_CONNECTION_TIMEOUT_MILLIS = 3_000L
private const val CONSUMER_POLL_MILLIS = 100L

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
  val quarantine = CompletionQuarantine(source)
  val recoveryMetrics = RecoveryMetrics(source, false)

  override fun close() = source.close()
}

internal fun completionListener(
  settings: KafkaDeliveryProperties,
  quarantine: CompletionQuarantine = CompletionQuarantine(
    DriverManagerDataSource(settings.database.url, settings.database.username, settings.database.password),
  ),
  meters: MeterRegistry? = null,
  afterProcessing: (ConsumerRecord<ByteArray, ByteArray>) -> Unit = {},
  process: (TransferCompletedV1) -> Unit,
): KafkaMessageListenerContainer<ByteArray, ByteArray> {
  val consumerFactory = completionConsumerFactory(settings)
  val recovery = CompletionPartitionRecovery(settings.consumerRetry)
  if (meters != null) {
    Gauge.builder("finops.kafka.consumer.blocked.partitions", recovery) {
      it.blockedCount.toDouble()
    }.register(meters)
  }
  val admin = Admin.create(settings.consumerSettings())
  val properties = ContainerProperties(settings.topic).apply {
    pollTimeout = CONSUMER_POLL_MILLIS
    ackMode = ContainerProperties.AckMode.RECORD
    isSyncCommits = true
    assignmentCommitOption = ContainerProperties.AssignmentCommitOption.NEVER
    shutdownTimeout = settings.timing.shutdownMillis
    isStopImmediate = true
    setSyncCommitTimeout(Duration.ofMillis(settings.timing.deliveryMillis.toLong()))
    setConsumerRebalanceListener(recovery)
    messageListener = MessageListener<ByteArray, ByteArray> { record ->
      val partition = TopicPartition(record.topic(), record.partition())
      val source = recovery.source(partition) { kafkaSource(admin, settings) }
      quarantine.consume(source, record, process)
      afterProcessing(record)
      recovery.processed(partition)
    }
  }
  val listener = object : KafkaMessageListenerContainer<ByteArray, ByteArray>(consumerFactory, properties) {
    override fun doStop(callback: Runnable, normal: Boolean) {
      super.doStop({
        recovery.close()
        admin.close(Duration.ZERO)
        callback.run()
      }, normal)
    }
  }
  recovery.container = listener
  listener.setBeanName("transfer-completion-listener")
  listener.setCommonErrorHandler(CompletionPartitionErrors(recovery))
  return listener
}

private fun completionConsumerFactory(
  settings: KafkaDeliveryProperties,
): DefaultKafkaConsumerFactory<ByteArray, ByteArray> {
  val config = settings.consumerSettings() + mapOf(
    ConsumerConfig.GROUP_ID_CONFIG to settings.groupId,
    ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
    ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "none",
    ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG to false,
    ConsumerConfig.MAX_POLL_RECORDS_CONFIG to 1,
    ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG to settings.timing.deliveryMillis,
  )
  return DefaultKafkaConsumerFactory(config, ByteArrayDeserializer(), ByteArrayDeserializer())
}

private fun kafkaSource(admin: Admin, settings: KafkaDeliveryProperties): KafkaSource = try {
  val wait = settings.timing.maxBlockMillis.toLong()
  val cluster = admin.describeCluster().clusterId().get(wait, MILLISECONDS)
  val topic = admin.describeTopics(
    listOf(settings.topic),
  ).allTopicNames().get(wait, MILLISECONDS).getValue(settings.topic)
  check(!cluster.isNullOrBlank() && topic.topicId() != Uuid.ZERO_UUID) { "Missing Kafka source identity" }
  KafkaSource(cluster, topic.topicId().toString())
} catch (failure: ExecutionException) {
  throw (failure.cause ?: failure)
} catch (failure: java.util.concurrent.TimeoutException) {
  throw TimeoutException("Kafka source metadata unavailable", failure)
}
