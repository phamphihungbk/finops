package com.finops.transfercompletion

import com.finops.eventdelivery.ConsumerDatabaseProperties
import com.finops.eventdelivery.Credentials
import com.finops.eventdelivery.KafkaDeliveryProperties
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit.SECONDS
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.common.acl.AccessControlEntry
import org.apache.kafka.common.acl.AclBinding
import org.apache.kafka.common.acl.AclOperation
import org.apache.kafka.common.acl.AclPermissionType
import org.apache.kafka.common.resource.PatternType
import org.apache.kafka.common.resource.ResourcePattern
import org.apache.kafka.common.resource.ResourceType
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName

// Only the SASL client listener is exposed. Controller and replication listeners stay inside this disposable broker.
private class AuthenticatedBroker :
  GenericContainer<AuthenticatedBroker>(
    DockerImageName.parse(
      "apache/kafka:3.9.1@sha256:4ceccc577f03f51f6af8dbfda55194d0d892f4fa7913ffbded567ce3895622ed",
    ),
  ) {
  init {
    withExposedPorts(9092)
    withCreateContainerCmdModifier { it.withEntrypoint("sh", "-ec") }
    withCommand(
      *arrayOf(
        """
      while [ ! -f /tmp/finops-kafka-ready ]; do sleep 0.1; done
      /opt/kafka/bin/kafka-storage.sh format -t MkU3OEVBNTcwNTJENDM2Qk -c /tmp/finops-kafka.properties
      exec /opt/kafka/bin/kafka-server-start.sh /tmp/finops-kafka.properties
        """.trimIndent(),
      ),
    )
    waitingFor(Wait.forLogMessage(".*Kafka Server started.*", 1).withStartupTimeout(Duration.ofSeconds(75)))
  }

  override fun containerIsStarting(containerInfo: com.github.dockerjava.api.command.InspectContainerResponse) {
    val properties = """
      process.roles=broker,controller
      node.id=1
      controller.quorum.voters=1@localhost:9093
      controller.listener.names=CONTROLLER
      inter.broker.listener.name=INTERNAL
      listeners=CLIENT://0.0.0.0:9092,CONTROLLER://0.0.0.0:9093,INTERNAL://0.0.0.0:9094
      advertised.listeners=CLIENT://$host:${getMappedPort(9092)},INTERNAL://localhost:9094
      listener.security.protocol.map=CLIENT:SASL_PLAINTEXT,CONTROLLER:PLAINTEXT,INTERNAL:PLAINTEXT
      sasl.enabled.mechanisms=PLAIN
      listener.name.client.plain.sasl.jaas.config=org.apache.kafka.common.security.plain.PlainLoginModule required user_admin="test-admin" user_publisher="test-publisher" user_reader="test-reader" user_other="test-other";
      authorizer.class.name=org.apache.kafka.metadata.authorizer.StandardAuthorizer
      super.users=User:admin;User:ANONYMOUS
      allow.everyone.if.no.acl.found=false
      auto.create.topics.enable=false
      log.dirs=/tmp/finops-kafka-data
      offsets.topic.replication.factor=1
      transaction.state.log.replication.factor=1
      transaction.state.log.min.isr=1
      group.initial.rebalance.delay.ms=0
    """.trimIndent()
    copyFileToContainer(Transferable.of(properties), "/tmp/finops-kafka.properties")
    copyFileToContainer(Transferable.of("ready"), "/tmp/finops-kafka-ready")
  }
}

internal object AuthenticatedKafka {
  private val broker by lazy { AuthenticatedBroker().apply { start() } }

  fun whileBrokerPaused(action: () -> Unit) {
    broker.dockerClient.pauseContainerCmd(broker.containerId).exec()
    try {
      action()
    } finally {
      broker.dockerClient.unpauseContainerCmd(broker.containerId).exec()
    }
  }

  private fun settings(): KafkaDeliveryProperties = KafkaDeliveryProperties().apply {
    bootstrapServers = "${broker.host}:${broker.getMappedPort(9092)}"
    securityProtocol = "SASL_PLAINTEXT"
    saslMechanism = "PLAIN"
    publisher = Credentials("publisher", "test-publisher")
    consumer = Credentials("reader", "test-reader")
  }

  fun configure(database: ConsumerDatabaseProperties): KafkaDeliveryProperties = settings().apply {
    val suffix = UUID.randomUUID().toString()
    topic = "finops-transfer-$suffix"
    groupId = "finops-completion-$suffix"
    this.database = database
    afterPropertiesSet()
    admin().use { admin ->
      admin.createAcls(
        listOf(
          acl(ResourceType.TOPIC, topic, "publisher", AclOperation.WRITE),
          acl(ResourceType.TOPIC, topic, "reader", AclOperation.READ),
          acl(ResourceType.GROUP, groupId, "reader", AclOperation.READ),
          acl(ResourceType.GROUP, "$groupId-replacement", "reader", AclOperation.READ),
          acl(ResourceType.CLUSTER, "kafka-cluster", "publisher", AclOperation.IDEMPOTENT_WRITE),
        ),
      ).all().get(15, SECONDS)
      // Make the topic visible after its ACLs in the broker metadata log.
      admin.createTopics(listOf(NewTopic(topic, 2, 1))).all().get(15, SECONDS)
    }
  }

  fun admin(): Admin = Admin.create(
    settings().apply { consumer = Credentials("admin", "test-admin") }.consumerSettings(),
  )

  fun producer(settings: KafkaDeliveryProperties): KafkaProducer<ByteArray, ByteArray> =
    KafkaProducer(settings.producerSettings(), ByteArraySerializer(), ByteArraySerializer())

  fun reader(settings: KafkaDeliveryProperties): KafkaConsumer<ByteArray, ByteArray> = KafkaConsumer(
    settings.consumerSettings() + mapOf(
      ConsumerConfig.GROUP_ID_CONFIG to settings.groupId,
      ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
      ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "none",
    ),
    ByteArrayDeserializer(),
    ByteArrayDeserializer(),
  )

  private fun acl(type: ResourceType, resource: String, principal: String, operation: AclOperation) = AclBinding(
    ResourcePattern(type, resource, PatternType.LITERAL),
    AccessControlEntry("User:$principal", "*", operation, AclPermissionType.ALLOW),
  )
}
