package com.finops.outbox.internal

import com.finops.eventdelivery.KafkaDeliveryProperties
import com.finops.eventdelivery.TransferCompletedCodec
import com.finops.eventdelivery.TransferCompletedV1
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit.MILLISECONDS
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.ListTopicsOptions
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.errors.AuthenticationException
import org.apache.kafka.common.errors.AuthorizationException
import org.apache.kafka.common.errors.RecordTooLargeException
import org.apache.kafka.common.errors.SerializationException
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException

private const val PUBLICATION_PROBE_STAGE = 3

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
      Admin.create(settings.producerSettings()),
    )
}

internal class KafkaOutboxPublisher(
  private val worker: OutboxWorker,
  private val settings: KafkaDeliveryProperties,
  private val producer: Producer<ByteArray, ByteArray>,
  private val metadata: Admin? = null,
) : SmartLifecycle,
  AutoCloseable {
  private val logger = LoggerFactory.getLogger(javaClass)
  private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
    Thread(runnable, "finops-outbox-publisher").apply { isDaemon = true }
  }

  @Volatile
  private var running = false

  @Volatile
  internal var configurationPaused = false
    private set
  private var consecutiveFailures = 0
  private var retryAt = System.nanoTime()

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
      try {
        producer.close(Duration.ZERO)
      } finally {
        metadata?.close(Duration.ZERO)
      }
    }
  }

  override fun close() = stop()

  private fun tick() {
    if (!running || configurationPaused || System.nanoTime() - retryAt < 0) return
    try {
      if (publishOne()) consecutiveFailures = 0
    } catch (interrupted: InterruptedException) {
      Thread.currentThread().interrupt()
    } catch (failure: KafkaException) {
      publicationFailed(failure)
    } catch (failure: ExecutionException) {
      publicationFailed(failure.cause ?: failure)
    } catch (failure: DataAccessException) {
      publicationFailed(failure)
    } catch (failure: TransactionException) {
      publicationFailed(failure)
    }
  }

  private fun publicationFailed(failure: Throwable) {
    configurationPaused = failure is AuthorizationException || failure is AuthenticationException ||
      failure is UnknownTopicOrPartitionException || (failure is TimeoutException && topicUnavailable())
    consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(PUBLICATION_PROBE_STAGE)
    retryAt = System.nanoTime() + MILLISECONDS.toNanos(settings.publicationRetry.jitteredDelay(consecutiveFailures))
    logger.warn(
      "Outbox publication incomplete ({}), configuration paused: {}",
      failure.javaClass.simpleName,
      configurationPaused,
    )
  }

  private fun topicUnavailable(): Boolean {
    val admin = metadata ?: return false
    val timeout = settings.timing.maxBlockMillis
    return try {
      settings.topic !in admin.listTopics(ListTopicsOptions().timeoutMs(timeout))
        .names().get(timeout.toLong(), MILLISECONDS)
    } catch (failure: ExecutionException) {
      failure.cause is UnknownTopicOrPartitionException || failure.cause is AuthorizationException
    } catch (_: java.util.concurrent.TimeoutException) {
      false
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      false
    }
  }

  internal fun publishOne(): Boolean {
    val claim = worker.claim(1, settings.timing.leaseMillis, settings.publicationRetry).singleOrNull() ?: return false
    val event = claim.event
    check(
      event.eventType == TransferCompletedCodec.EVENT_TYPE &&
        event.schemaVersion == TransferCompletedCodec.SCHEMA_VERSION,
    )
    val payload = TransferCompletedV1(event.eventId, event.transferId, event.occurredAt)
    val key = payload.transferId.toString().toByteArray(Charsets.UTF_8)
    val record = ProducerRecord(settings.topic, key, TransferCompletedCodec.encode(payload))
    if (send(record, claim)) worker.acknowledge(event.eventId, claim.token)
    return true
  }

  private fun send(record: ProducerRecord<ByteArray, ByteArray>, claim: OutboxClaim): Boolean = try {
    producer.send(record).get()
    true
  } catch (failure: ExecutionException) {
    parkConfirmedFailure(claim, failure.cause ?: failure, failure)
  } catch (failure: KafkaException) {
    parkConfirmedFailure(claim, failure, failure)
  }

  private fun parkConfirmedFailure(claim: OutboxClaim, failure: Throwable, original: Exception): Boolean {
    val reason = when (failure) {
      is RecordTooLargeException -> "RECORD_TOO_LARGE"
      is SerializationException -> "SERIALIZATION"
      else -> throw original
    }
    worker.park(claim.event.eventId, claim.token, reason)
    return false
  }
}
