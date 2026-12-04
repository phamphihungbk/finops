package com.finops.notification

import com.finops.notification.internal.NotificationsConfiguration
import com.finops.outbox.internal.KafkaOutboxPublisher
import com.finops.outbox.internal.KafkaPublisherConfiguration
import com.finops.outbox.internal.OutboxWorker
import com.finops.transfercompletion.AuthenticatedKafka
import com.finops.transfercompletion.internal.TransferCompletionConfiguration
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit.SECONDS
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext

internal class NotificationActivationTest : NotificationFixture() {
  @Autowired private lateinit var worker: OutboxWorker

  @Autowired private lateinit var application: ApplicationContext

  @Test
  fun `NT-05 default startup has no Kafka workers and leaves a new committed outbox event pending`() {
    assertThat(application.containsBean("notificationsListener")).isFalse()
    assertThat(application.containsBean("transferCompletionListener")).isFalse()
    assertThat(application.getBeansOfType(KafkaOutboxPublisher::class.java)).isEmpty()
    assertThat(published(event(post()))).isFalse()
  }

  @Test
  fun `NT-01 NT-07 NT-08 both groups receive committed events during independent activation and restart`() {
    val env = environment()
    val first = post()
    runner().withPropertyValues(*completionProperties(env)).run { core ->
      assertThat(core).hasNotFailed()
      val firstEvent = event(first)
      await("publication and original consumer commit") { complete(first.id.value) && published(firstEvent) }
      assertThat(notification(first.id.value)).isFalse()
      val notifications = notificationRunner().withPropertyValues(*notificationProperties(env))
      notifications.run { context ->
        assertThat(context).hasNotFailed()
        await("Notifications read retained event") { notification(first.id.value) }
        await("first Notifications offset committed") { (offset(env, 0) ?: offset(env, 1)) == 1L }
      }
      val positions = listOf(offset(env), offset(env, 1))
      val second = post()
      val secondEvent = event(second)
      await("publication and completion continue while Notifications disabled") {
        complete(second.id.value) && published(secondEvent)
      }
      assertThat(notification(second.id.value)).isFalse()
      assertThat(listOf(offset(env), offset(env, 1))).isEqualTo(positions)
      notifications.run { context ->
        assertThat(context).hasNotFailed()
        await("Notifications resumed") { notification(second.id.value) }
        assertThat(notification(first.id.value)).isTrue()
        assertThat(core).hasNotFailed()
      }
    }
  }

  @Test
  fun `NT-06 enabled Notifications rejects missing settings and a colliding group`() {
    notificationRunner().withPropertyValues("finops.notifications.enabled=true").run { assertThat(it).hasFailed() }
    val env = environment()
    notificationRunner().withPropertyValues(
      *notificationProperties(env),
      "finops.kafka.group-id=${env.settings.groupId}",
    ).run { assertThat(it.startupFailure).hasStackTraceContaining("separate Kafka group") }
    val unprovisioned = "notification-absent-${UUID.randomUUID()}"
    notificationRunner().withPropertyValues(
      *notificationProperties(env),
      "finops.notifications.topic=$unprovisioned",
    ).run {
      assertThat(it).hasNotFailed()
      AuthenticatedKafka.admin().use { admin ->
        assertThat(admin.listTopics().names().get(5, SECONDS)).doesNotContain(unprovisioned)
      }
    }
  }

  @Test
  fun `NT-02 broker permits Notifications only its read and group authority`() {
    val env = environment()
    val event = newEvent()
    send(env.completion, event, partition = 0)
    notificationRunner().withPropertyValues(*notificationProperties(env)).run {
      await("authorized topic and group read") { offset(env) == 1L }
    }
    val settings = env.settings.listenerSettings().client
    assertThat(
      catchThrowable {
        KafkaProducer(
          settings + (ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG to false),
          ByteArraySerializer(),
          ByteArraySerializer(),
        ).use {
          it.send(ProducerRecord(env.settings.topic, byteArrayOf(1), byteArrayOf(2))).get(8, SECONDS)
        }
      },
    ).hasStackTraceContaining("TopicAuthorizationException")
    assertThat(
      catchThrowable {
        KafkaConsumer(
          settings + mapOf(
            ConsumerConfig.GROUP_ID_CONFIG to env.completion.groupId,
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
          ),
          ByteArrayDeserializer(),
          ByteArrayDeserializer(),
        ).use {
          it.subscribe(listOf(env.settings.topic))
          it.poll(Duration.ofSeconds(8))
        }
      },
    ).hasStackTraceContaining("GroupAuthorizationException")
    assertThat(logEnd(env.completion, 0)).isEqualTo(1L)
  }

  private fun complete(transfer: UUID) = observer.jdbc.queryForObject(
    "select exists(select 1 from finops_delivery.transfer_completion where transfer_id = ?)",
    Boolean::class.java,
    transfer,
  ) == true

  private fun notification(transfer: UUID) = observer.jdbc.queryForObject(
    "select exists(select 1 from finops_notifications.notification where transfer_id = ?)",
    Boolean::class.java,
    transfer,
  ) == true

  private fun runner() = ApplicationContextRunner()
    .withUserConfiguration(KafkaPublisherConfiguration::class.java, TransferCompletionConfiguration::class.java)
    .withBean(OutboxWorker::class.java, { worker })

  private fun notificationRunner() =
    ApplicationContextRunner().withUserConfiguration(NotificationsConfiguration::class.java)

  private fun completionProperties(env: NotificationEnvironment): Array<String> = with(env.completion) {
    arrayOf(
      "finops.kafka.enabled=true",
      "finops.kafka.bootstrap-servers=$bootstrapServers",
      "finops.kafka.topic=$topic",
      "finops.kafka.group-id=$groupId",
      "finops.kafka.security-protocol=$securityProtocol",
      "finops.kafka.sasl-mechanism=$saslMechanism",
      "finops.kafka.publisher.username=${publisher.username}",
      "finops.kafka.publisher.password=${publisher.password}",
      "finops.kafka.consumer.username=${consumer.username}",
      "finops.kafka.consumer.password=${consumer.password}",
      "finops.kafka.database.url=${database.url}",
      "finops.kafka.database.username=${database.username}",
      "finops.kafka.database.password=${database.password}",
      "finops.kafka.timing.poll-millis=50",
    )
  }

  private fun notificationProperties(env: NotificationEnvironment): Array<String> = with(env.settings) {
    arrayOf(
      "finops.notifications.enabled=true",
      "finops.notifications.bootstrap-servers=$bootstrapServers",
      "finops.notifications.topic=$topic",
      "finops.notifications.group-id=$groupId",
      "finops.notifications.security-protocol=$securityProtocol",
      "finops.notifications.sasl-mechanism=$saslMechanism",
      "finops.notifications.consumer.username=${consumer.username}",
      "finops.notifications.consumer.password=${consumer.password}",
      "finops.notifications.database.url=${database.url}",
      "finops.notifications.database.username=${database.username}",
      "finops.notifications.database.password=${database.password}",
    )
  }
}
