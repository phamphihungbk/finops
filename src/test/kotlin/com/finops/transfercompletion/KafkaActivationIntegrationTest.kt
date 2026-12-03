package com.finops.transfercompletion

import com.finops.eventdelivery.Credentials
import com.finops.eventdelivery.KafkaDeliveryProperties
import com.finops.eventdelivery.TransferCompletedCodec
import com.finops.outbox.internal.KafkaOutboxPublisher
import com.finops.outbox.internal.KafkaPublisherConfiguration
import com.finops.outbox.internal.OutboxWorker
import com.finops.transfercompletion.internal.TransferCompletionConfiguration
import java.util.concurrent.TimeUnit.SECONDS
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext

internal class KafkaActivationIntegrationTest : KafkaDeliveryFixture() {
  @Autowired
  private lateinit var worker: OutboxWorker

  @Autowired
  private lateinit var application: ApplicationContext

  @Test
  fun `default stays broker free and enabled application delivers a pending transfer`() {
    assertThat(application.getBeansOfType(KafkaOutboxPublisher::class.java)).isEmpty()
    val transfer = post()
    val eventId = event(transfer)
    val settings = settings()
    assertThat(published(eventId)).isFalse()
    runner().withPropertyValues(*properties(settings)).run { context ->
      assertThat(context).hasNotFailed()
      await("end-to-end broker delivery") {
        published(eventId) && jdbc.queryForObject(
          "select count(*) from finops_delivery.transfer_completion where event_id = ?",
          Int::class.java,
          eventId,
        ) == 1
      }
    }
  }

  @Test
  fun `enabled configuration rejects missing settings and weakened producer settings`() {
    runner().withPropertyValues("finops.kafka.enabled=true").run { assertThat(it).hasFailed() }
    val settings = settings()
    for ((invalid, reason) in listOf(
      "finops.kafka.idempotence=false" to "acks=all and idempotence",
      "finops.kafka.acks=1" to "acks=all and idempotence",
      "finops.kafka.timing.lease-millis=1000" to "Outbox lease must exceed",
      "finops.kafka.consumer.username=publisher" to "require separate identities",
    )) {
      runner().withPropertyValues(*properties(settings), invalid).run {
        assertThat(it.startupFailure).hasStackTraceContaining(reason)
      }
    }
  }

  @Test
  fun `broker admits approved publisher and reader but rejects other writes and invalid credentials`() {
    val settings = settings()
    val event = newEvent()
    val metadata = send(settings, event)
    val message = records(settings, metadata.partition(), 1).single()
    assertThat(TransferCompletedCodec.decode(message.key(), message.value())).isEqualTo(event)
    for (principal in listOf(settings.consumer, Credentials("other", "test-other"))) {
      val failure = deniedWrite(settings, principal)
      assertThat(failure).hasStackTraceContaining("TopicAuthorizationException")
    }
    assertThat(deniedWrite(settings, Credentials("publisher", "wrong")))
      .hasStackTraceContaining("SaslAuthenticationException")
    assertThat(logEnd(settings, metadata.partition())).isEqualTo(1L)
  }

  private fun deniedWrite(settings: KafkaDeliveryProperties, actor: Credentials): Throwable = runCatching {
    val approved = settings.publisher
    settings.publisher = actor
    try {
      // Probe the topic's WRITE ACL directly, without requesting cluster-level idempotent write.
      val config = settings.producerSettings() + (ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG to false)
      KafkaProducer(config, ByteArraySerializer(), ByteArraySerializer()).use {
        it.send(ProducerRecord(settings.topic, byteArrayOf(1), byteArrayOf(2))).get(8, SECONDS)
      }
    } finally {
      settings.publisher = approved
    }
  }.exceptionOrNull() ?: error("Unauthorized send unexpectedly succeeded")

  private fun runner(): ApplicationContextRunner = ApplicationContextRunner()
    .withUserConfiguration(KafkaPublisherConfiguration::class.java, TransferCompletionConfiguration::class.java)
    .withBean(OutboxWorker::class.java, { worker })

  private fun properties(settings: KafkaDeliveryProperties): Array<String> = arrayOf(
    "finops.kafka.enabled=true",
    "finops.kafka.bootstrap-servers=${settings.bootstrapServers}",
    "finops.kafka.topic=${settings.topic}",
    "finops.kafka.group-id=${settings.groupId}",
    "finops.kafka.security-protocol=${settings.securityProtocol}",
    "finops.kafka.sasl-mechanism=${settings.saslMechanism}",
    "finops.kafka.publisher.username=${settings.publisher.username}",
    "finops.kafka.publisher.password=${settings.publisher.password}",
    "finops.kafka.consumer.username=${settings.consumer.username}",
    "finops.kafka.consumer.password=${settings.consumer.password}",
    "finops.kafka.database.url=${settings.database.url}",
    "finops.kafka.database.username=${settings.database.username}",
    "finops.kafka.database.password=${settings.database.password}",
    "finops.kafka.timing.poll-millis=50",
  )
}
