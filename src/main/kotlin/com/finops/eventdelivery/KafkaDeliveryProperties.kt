package com.finops.eventdelivery

import org.apache.kafka.clients.CommonClientConfigs
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.common.config.SaslConfigs
import org.springframework.beans.factory.InitializingBean
import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("finops.kafka")
class KafkaDeliveryProperties : InitializingBean {
  var bootstrapServers = ""
  var topic = ""
  var groupId = ""
  var securityProtocol = "SASL_SSL"
  var saslMechanism = "SCRAM-SHA-256"
  var publisher = Credentials()
  var consumer = Credentials()
  var database = ConsumerDatabaseProperties()
  var timing = KafkaDeliveryTiming()
  var publicationRetry = RecoveryTiming.publication()
  var consumerRetry = RecoveryTiming.consumption()
  var acks = "all"
  var idempotence = true

  override fun afterPropertiesSet() {
    require(listOf(bootstrapServers, topic, groupId).all { it.isNotBlank() }) {
      "Enabled Kafka delivery requires broker, topic, and group settings"
    }
    require(publisher.username != consumer.username) { "Kafka publisher and consumer require separate identities" }
    require(acks == "all" && idempotence) { "Kafka publisher requires acks=all and idempotence" }
    verifyKafkaConnection(bootstrapServers, securityProtocol, saslMechanism)
    publisher.verify()
    consumer.verify()
    database.verify()
    timing.verify()
    publicationRetry.verify()
    consumerRetry.verify()
  }

  fun producerSettings(): Map<String, Any> = clientSettings(publisher) + mapOf(
    ProducerConfig.ACKS_CONFIG to acks,
    ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG to idempotence,
    ProducerConfig.MAX_BLOCK_MS_CONFIG to timing.maxBlockMillis.toLong(),
    ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG to timing.deliveryMillis,
    ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG to timing.requestMillis,
    ProducerConfig.LINGER_MS_CONFIG to 0L,
  )

  fun consumerSettings(): Map<String, Any> = clientSettings(consumer)

  private fun clientSettings(credentials: Credentials) =
    authenticatedKafkaSettings(bootstrapServers, securityProtocol, saslMechanism, credentials)
}

internal fun verifyKafkaConnection(bootstrapServers: String, securityProtocol: String, saslMechanism: String) {
  require(securityProtocol in setOf("SASL_SSL", "SASL_PLAINTEXT")) { "Kafka requires an authenticated SASL listener" }
  require(saslMechanism in setOf("PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512")) { "Unsupported Kafka SASL mechanism" }
  require(bootstrapServers.split(',').all { it.isNotBlank() }) { "Kafka broker list contains a blank entry" }
}

internal fun authenticatedKafkaSettings(
  bootstrapServers: String,
  securityProtocol: String,
  saslMechanism: String,
  credentials: Credentials,
): Map<String, Any> {
  val module = if (saslMechanism == "PLAIN") "plain.PlainLoginModule" else "scram.ScramLoginModule"
  return mapOf(
    CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG to bootstrapServers,
    CommonClientConfigs.SECURITY_PROTOCOL_CONFIG to securityProtocol,
    SaslConfigs.SASL_MECHANISM to saslMechanism,
    SaslConfigs.SASL_JAAS_CONFIG to
      "org.apache.kafka.common.security.$module required " +
      "username=${credentials.username.jaasString()} password=${credentials.password.jaasString()};",
  )
}

private fun String.jaasString(): String = "\"${replace("\\", "\\\\").replace("\"", "\\\"")}\""

class Credentials(var username: String = "", var password: String = "") {
  internal fun verify() {
    require(username.isNotBlank() && password.isNotBlank() && (username + password).none { it.isISOControl() }) {
      "Enabled Kafka delivery requires valid publisher and consumer credentials"
    }
  }
}

class ConsumerDatabaseProperties(var url: String = "", var username: String = "", var password: String = "") {
  internal fun verify() {
    require(listOf(url, username, password).all { it.isNotBlank() }) {
      "Enabled Kafka delivery requires separate consumer PostgreSQL connection settings"
    }
  }
}

private const val DEFAULT_MAX_BLOCK_MILLIS = 3_000
private const val DEFAULT_REQUEST_MILLIS = 5_000
private const val DEFAULT_DELIVERY_MILLIS = 10_000
private const val DEFAULT_ACKNOWLEDGMENT_MARGIN_MILLIS = 3_000
private const val DEFAULT_LEASE_MILLIS = 30_000
private const val DEFAULT_POLL_MILLIS = 1_000L
private const val DEFAULT_SHUTDOWN_MILLIS = 5_000L
private const val MIN_LEASE_MILLIS = 1_000
private const val MAX_LEASE_MILLIS = 300_000

class KafkaDeliveryTiming {
  var maxBlockMillis = DEFAULT_MAX_BLOCK_MILLIS
  var requestMillis = DEFAULT_REQUEST_MILLIS
  var deliveryMillis = DEFAULT_DELIVERY_MILLIS
  var acknowledgmentMarginMillis = DEFAULT_ACKNOWLEDGMENT_MARGIN_MILLIS
  var leaseMillis = DEFAULT_LEASE_MILLIS
  var pollMillis = DEFAULT_POLL_MILLIS
  var shutdownMillis = DEFAULT_SHUTDOWN_MILLIS

  internal fun verify() {
    require(maxBlockMillis > 0 && requestMillis > 0 && deliveryMillis >= requestMillis)
    require(acknowledgmentMarginMillis > 0 && pollMillis > 0 && shutdownMillis > 0)
    require(
      leaseMillis in MIN_LEASE_MILLIS..MAX_LEASE_MILLIS &&
        leaseMillis > maxBlockMillis.toLong() + deliveryMillis + acknowledgmentMarginMillis,
    ) {
      "Outbox lease must exceed Kafka send blocking, delivery timeout, and acknowledgment margin"
    }
  }
}
