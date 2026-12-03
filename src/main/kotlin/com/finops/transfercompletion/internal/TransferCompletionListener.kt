package com.finops.transfercompletion.internal

import com.finops.eventdelivery.KafkaDeliveryProperties
import com.finops.eventdelivery.TransferCompletedCodec
import com.finops.eventdelivery.TransferCompletedV1
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.time.Duration
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.kafka.core.DefaultKafkaConsumerFactory
import org.springframework.kafka.listener.CommonContainerStoppingErrorHandler
import org.springframework.kafka.listener.ConsumerAwareRebalanceListener
import org.springframework.kafka.listener.ContainerProperties
import org.springframework.kafka.listener.KafkaMessageListenerContainer
import org.springframework.kafka.listener.MessageListener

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
  ): KafkaMessageListenerContainer<ByteArray, ByteArray> =
    completionListener(settings) { completionDatabase.store.process(it) }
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

  override fun close() = source.close()
}

internal fun completionListener(
  settings: KafkaDeliveryProperties,
  process: (TransferCompletedV1) -> Unit,
): KafkaMessageListenerContainer<ByteArray, ByteArray> {
  val config = settings.consumerSettings() + mapOf(
    ConsumerConfig.GROUP_ID_CONFIG to settings.groupId,
    ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
    ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "none",
    ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG to false,
    ConsumerConfig.MAX_POLL_RECORDS_CONFIG to 1,
    ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG to settings.timing.deliveryMillis,
  )
  val consumerFactory = DefaultKafkaConsumerFactory(config, ByteArrayDeserializer(), ByteArrayDeserializer())
  val properties = ContainerProperties(settings.topic).apply {
    ackMode = ContainerProperties.AckMode.RECORD
    isSyncCommits = true
    assignmentCommitOption = ContainerProperties.AssignmentCommitOption.NEVER
    shutdownTimeout = settings.timing.shutdownMillis
    isStopImmediate = true
    setSyncCommitTimeout(Duration.ofMillis(settings.timing.deliveryMillis.toLong()))
    setConsumerRebalanceListener(CompletionOffsets())
    messageListener = MessageListener<ByteArray, ByteArray> { record ->
      val event = runCatching { TransferCompletedCodec.decode(record.key(), record.value()) }.getOrElse { failure ->
        if (failure !is Exception) throw failure
        // Decoder diagnostics can contain the malformed record. Keep payloads out of listener logs.
        throw IllegalArgumentException("Invalid completion event (${failure.javaClass.simpleName})")
      }
      process(event)
    }
  }
  return KafkaMessageListenerContainer(consumerFactory, properties).apply {
    setBeanName("transfer-completion-listener")
    setCommonErrorHandler(CommonContainerStoppingErrorHandler())
  }
}

private class CompletionOffsets : ConsumerAwareRebalanceListener {
  override fun onPartitionsAssigned(consumer: Consumer<*, *>, partitions: Collection<TopicPartition>) {
    if (partitions.isEmpty()) return
    val committed = consumer.committed(partitions.toSet())
    val beginning = consumer.beginningOffsets(partitions)
    val end = consumer.endOffsets(partitions)
    for (partition in partitions) {
      val first = beginning.getValue(partition)
      val position = committed[partition]?.offset() ?: first
      check(position in first..end.getValue(partition)) { "Committed completion offset is out of range for $partition" }
      consumer.seek(partition, position)
    }
  }
}
