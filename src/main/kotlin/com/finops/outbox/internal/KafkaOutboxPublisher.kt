package com.finops.outbox.internal

import com.finops.eventdelivery.KafkaDeliveryProperties
import com.finops.eventdelivery.TransferCompletedCodec
import com.finops.eventdelivery.TransferCompletedV1
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit.MILLISECONDS
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = ["finops.kafka.enabled"], havingValue = "true")
@EnableConfigurationProperties(KafkaDeliveryProperties::class)
internal class KafkaPublisherConfiguration {
  @Bean
  fun kafkaOutboxPublisher(worker: OutboxWorker, settings: KafkaDeliveryProperties): KafkaOutboxPublisher =
    KafkaOutboxPublisher(
      worker,
      settings,
      KafkaProducer(settings.producerSettings(), ByteArraySerializer(), ByteArraySerializer()),
    )
}

internal class KafkaOutboxPublisher(
  private val worker: OutboxWorker,
  private val settings: KafkaDeliveryProperties,
  private val producer: Producer<ByteArray, ByteArray>,
) : SmartLifecycle,
  AutoCloseable {
  private val logger = LoggerFactory.getLogger(javaClass)
  private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
    Thread(runnable, "finops-outbox-publisher").apply { isDaemon = true }
  }

  @Volatile
  private var running = false

  @Synchronized
  override fun start() {
    if (running) return
    check(!executor.isShutdown) { "A stopped outbox publisher cannot restart" }
    running = true
    executor.scheduleWithFixedDelay(::tick, 0, settings.timing.pollMillis, MILLISECONDS)
  }

  override fun isRunning() = running

  @Synchronized
  override fun stop() {
    if (executor.isShutdown) return
    running = false
    executor.shutdown()
    try {
      if (!executor.awaitTermination(settings.timing.shutdownMillis, MILLISECONDS)) executor.shutdownNow()
    } catch (interrupted: InterruptedException) {
      executor.shutdownNow()
      Thread.currentThread().interrupt()
    } finally {
      producer.close(Duration.ZERO)
    }
  }

  override fun close() = stop()

  private fun tick() {
    try {
      if (running) publishOne()
    } catch (interrupted: InterruptedException) {
      Thread.currentThread().interrupt()
    } catch (failure: KafkaException) {
      warn(failure)
    } catch (failure: ExecutionException) {
      warn(failure)
    } catch (failure: DataAccessException) {
      warn(failure)
    } catch (failure: TransactionException) {
      warn(failure)
    }
  }

  private fun warn(failure: Exception) {
    logger.warn(
      "Outbox publication did not complete ({}); a committed claim can recover at expiry",
      failure.javaClass.simpleName,
    )
  }

  internal fun publishOne() {
    val claim = worker.claim(1, settings.timing.leaseMillis).singleOrNull() ?: return
    val event = claim.event
    check(
      event.eventType == TransferCompletedCodec.EVENT_TYPE &&
        event.schemaVersion == TransferCompletedCodec.SCHEMA_VERSION,
    )
    val payload = TransferCompletedV1(event.eventId, event.transferId, event.occurredAt)
    val key = payload.transferId.toString().toByteArray(Charsets.UTF_8)
    producer.send(ProducerRecord(settings.topic, key, TransferCompletedCodec.encode(payload))).get()
    worker.acknowledge(event.eventId, claim.token)
  }
}
