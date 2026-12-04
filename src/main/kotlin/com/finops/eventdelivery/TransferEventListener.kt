package com.finops.eventdelivery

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
import org.springframework.kafka.core.DefaultKafkaConsumerFactory
import org.springframework.kafka.listener.ContainerProperties
import org.springframework.kafka.listener.KafkaMessageListenerContainer
import org.springframework.kafka.listener.MessageListener

private const val CONSUMER_POLL_MILLIS = 100L

internal data class ConsumerListenerSettings(
  val topic: String,
  val groupId: String,
  val client: Map<String, Any>,
  val timing: KafkaDeliveryTiming,
  val retry: RecoveryTiming,
)

internal fun transferEventListener(
  settings: ConsumerListenerSettings,
  quarantine: EventQuarantine,
  meters: MeterRegistry?,
  afterProcessing: (ConsumerRecord<ByteArray, ByteArray>) -> Unit = {},
  process: (TransferCompletedV1) -> Unit,
): KafkaMessageListenerContainer<ByteArray, ByteArray> {
  val consumer = quarantine.consumer
  val consumerFactory = consumerFactory(settings)
  val recovery = PartitionRecovery(settings.retry, consumer.logicalName)
  if (meters != null) {
    val name = if (consumer == TransferEventConsumer.COMPLETION) {
      "finops.kafka.consumer.blocked.partitions"
    } else {
      "finops.kafka.notifications.blocked.partitions"
    }
    Gauge.builder(name, recovery) {
      it.blockedCount.toDouble()
    }.register(meters)
  }
  val admin = Admin.create(settings.client)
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
  listener.setBeanName("${consumer.logicalName}-listener")
  listener.setCommonErrorHandler(PartitionErrors(recovery))
  return listener
}

private fun consumerFactory(settings: ConsumerListenerSettings): DefaultKafkaConsumerFactory<ByteArray, ByteArray> {
  val config = settings.client + mapOf(
    ConsumerConfig.GROUP_ID_CONFIG to settings.groupId,
    ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
    ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "none",
    ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG to false,
    ConsumerConfig.MAX_POLL_RECORDS_CONFIG to 1,
    ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG to settings.timing.deliveryMillis,
  )
  return DefaultKafkaConsumerFactory(config, ByteArrayDeserializer(), ByteArrayDeserializer())
}

private fun kafkaSource(admin: Admin, settings: ConsumerListenerSettings): KafkaSource = try {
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
