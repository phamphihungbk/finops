package com.finops.eventoperator

import com.finops.eventdelivery.Credentials
import com.finops.eventdelivery.KafkaDeliveryProperties
import com.finops.notification.NotificationReplay
import com.finops.transfercompletion.CompletionReplay
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties
import java.util.UUID
import java.util.concurrent.TimeUnit.SECONDS
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.common.TopicPartition
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

private const val ACCESS_TIMEOUT_SECONDS = 5L
private const val MUTATION_ARGUMENTS = 3

fun runRecoveryCli(args: List<String>, environment: Map<String, String> = System.getenv()) {
  when (args.firstOrNull()) {
    "replay", "replay-notification", "release" -> {
      require(args.size == MUTATION_ARGUMENTS && args[2].isNotBlank()) { "Specify one target and an audit reason" }
      operatorConnection(environment).use { connection -> runMutation(connection, args) }
    }

    "inspect" -> {
      require(args.size == 2)
      inspect(args[1], environment)
    }
    else -> error("Use replay, replay-notification, release, or inspect")
  }
}

private fun runMutation(connection: Connection, args: List<String>) {
  val target = args[1]
  val reason = args[2]
  val result = when (args[0]) {
    "replay" -> CompletionReplay(connection).replay(target.toLong(), reason)
    "replay-notification" -> NotificationReplay(connection).replay(target.toLong(), reason)
    else -> {
      val released = jdbc(connection).queryForObject(
        "select finops.release_outbox_event(?, ?)",
        Boolean::class.java,
        UUID.fromString(target),
        reason,
      )
      if (released == true) "RELEASED" else "NOT_PARKED"
    }
  }
  println(result)
}

private fun operatorConnection(environment: Map<String, String>): Connection = DriverManager.getConnection(
  environment.required("FINOPS_OPERATOR_DB_URL"),
  Properties().apply {
    setProperty("user", environment.required("FINOPS_OPERATOR_DB_USER"))
    setProperty("password", environment.required("FINOPS_OPERATOR_DB_PASSWORD"))
    setProperty("connectTimeout", "5")
    setProperty("socketTimeout", "15")
    setProperty("options", "-c statement_timeout=10000 -c idle_session_timeout=30000")
  },
)

private fun jdbc(connection: Connection) = JdbcTemplate(SingleConnectionDataSource(connection, true))

private fun inspect(view: String, environment: Map<String, String>) {
  if (view == "offsets" || view == "notification-offsets") {
    inspectOffsets(environment, notifications = view == "notification-offsets")
    return
  }
  val query = when (view) {
    "outbox" -> "select * from finops.outbox_recovery_status where published_at is null order by recorded_at limit 100"
    "quarantine" -> "select * from finops_delivery.quarantine_status order by quarantine_id desc limit 100"
    "replays" -> "select * from finops_delivery.replay_audit order by started_at desc limit 100"
    "notification-quarantine" ->
      "select * from finops_notifications.quarantine_status order by quarantine_id desc limit 100"
    "notification-replays" ->
      "select * from finops_notifications.replay_status order by started_at desc limit 100"
    "releases" -> "select * from finops.outbox_release_audit order by released_at desc limit 100"
    else -> error("Unknown diagnostic view")
  }
  operatorConnection(environment).use { connection -> jdbc(connection).queryForList(query).forEach(::println) }
}

private fun inspectOffsets(environment: Map<String, String>, notifications: Boolean) {
  val settings = KafkaDeliveryProperties().apply {
    bootstrapServers = environment.required(if (notifications) "FINOPS_NOTIFICATION_BROKERS" else "FINOPS_BROKERS")
    topic = environment.required(if (notifications) "FINOPS_NOTIFICATION_TOPIC" else "FINOPS_TRANSFER_TOPIC")
    groupId = environment.required(if (notifications) "FINOPS_NOTIFICATION_GROUP" else "FINOPS_COMPLETION_GROUP")
    securityProtocol = environment["FINOPS_DIAGNOSTIC_SECURITY_PROTOCOL"] ?: securityProtocol
    saslMechanism = environment["FINOPS_DIAGNOSTIC_SASL_MECHANISM"] ?: saslMechanism
    consumer = Credentials(
      environment.required("FINOPS_DIAGNOSTIC_KAFKA_USER"),
      environment.required("FINOPS_DIAGNOSTIC_KAFKA_PASSWORD"),
    )
  }
  Admin.create(settings.consumerSettings()).use { admin ->
    val topic = admin.describeTopics(listOf(settings.topic)).allTopicNames()
      .get(ACCESS_TIMEOUT_SECONDS, SECONDS).getValue(settings.topic)
    val partitions = topic.partitions().map { TopicPartition(settings.topic, it.partition()) }
    val committed = admin.listConsumerGroupOffsets(settings.groupId).partitionsToOffsetAndMetadata()
      .get(ACCESS_TIMEOUT_SECONDS, SECONDS)
    val first = admin.listOffsets(partitions.associateWith { OffsetSpec.earliest() }).all()
      .get(ACCESS_TIMEOUT_SECONDS, SECONDS)
    val end = admin.listOffsets(partitions.associateWith { OffsetSpec.latest() }).all()
      .get(ACCESS_TIMEOUT_SECONDS, SECONDS)
    for (partition in partitions) {
      val position = committed[partition]?.offset()
      val retained = first.getValue(partition).offset()..end.getValue(partition).offset()
      println("$partition committed=$position retained=$retained gap=${position != null && position !in retained}")
    }
  }
}

private fun Map<String, String>.required(key: String) = requireNotNull(get(key)) { "Missing $key" }
