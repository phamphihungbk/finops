package com.finops.eventdelivery

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.ByteBuffer
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

private const val NANOS_PER_MICROSECOND = 1_000

// PostgreSQL's finite timestamptz range starts on Julian day zero and ends before 294277 AD.
private val postgresTimestampStart = Instant.parse("-4713-11-24T00:00:00Z")
private val postgresTimestampEnd = Instant.parse("+294277-01-01T00:00:00Z")

data class TransferCompletedV1(val eventId: UUID, val transferId: UUID, val occurredAt: Instant) {
  init {
    require(occurredAt.nano % NANOS_PER_MICROSECOND == 0) {
      "Completion time must have PostgreSQL microsecond precision"
    }
    require(occurredAt >= postgresTimestampStart && occurredAt < postgresTimestampEnd) {
      "Completion time is outside the PostgreSQL timestamp range"
    }
  }
}

object TransferCompletedCodec {
  const val EVENT_TYPE = "TransferCompleted"
  const val SCHEMA_VERSION: Short = 1

  private val mapper = ObjectMapper()
    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
  private val fields = setOf("eventId", "eventType", "schemaVersion", "transferId", "occurredAt")

  fun encode(event: TransferCompletedV1): ByteArray = mapper.writeValueAsBytes(
    mapper.createObjectNode()
      .put("eventId", event.eventId.toString())
      .put("eventType", EVENT_TYPE)
      .put("schemaVersion", SCHEMA_VERSION)
      .put("transferId", event.transferId.toString())
      .put("occurredAt", event.occurredAt.toString()),
  )

  fun decode(key: ByteArray?, value: ByteArray?): TransferCompletedV1 {
    requireNotNull(value) { "Completion value is missing" }
    val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(value)).toString()
    val node = requireNotNull(mapper.readTree(text)) { "Completion value is empty" }
    require(node.isObject && node.fieldNames().asSequence().toSet() == fields) { "Invalid completion envelope fields" }
    require(node.string("eventType") == EVENT_TYPE) { "Unsupported event type" }
    val version = node["schemaVersion"]
    require(version.isIntegralNumber && version.canConvertToInt() && version.intValue() == SCHEMA_VERSION.toInt()) {
      "Unsupported event schema version"
    }
    val transferId = canonicalUuid(node.string("transferId"))
    require(key != null && key.contentEquals(transferId.toString().toByteArray(Charsets.UTF_8))) {
      "Kafka key must match the transfer ID"
    }
    return TransferCompletedV1(
      canonicalUuid(node.string("eventId")),
      transferId,
      OffsetDateTime.parse(node.string("occurredAt")).toInstant(),
    )
  }

  private fun canonicalUuid(value: String): UUID = UUID.fromString(value).also {
    require(it.toString().equals(value, ignoreCase = true)) { "Invalid UUID representation" }
  }

  private fun JsonNode.string(name: String): String {
    val value = get(name)
    require(value.isTextual) { "Invalid completion field: $name" }
    return value.textValue()
  }
}
