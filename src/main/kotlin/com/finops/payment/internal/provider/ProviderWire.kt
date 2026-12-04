package com.finops.payment.internal.provider

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.finops.payment.PaymentObservation
import com.finops.payment.ProviderIntent
import com.finops.payment.ProviderOutcome
import com.finops.payment.ProviderRequestId
import com.finops.shared.Currency
import com.finops.shared.Money
import java.util.UUID

internal const val INSTANCE_HEADER = "X-Simulator-Instance-Id"
internal const val MAX_WIRE_BYTES = 16_384

internal val providerWireMapper = ObjectMapper(
  JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build(),
)
  .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

internal object ProviderWire {
  private val intentFields = setOf("beneficiaryReference", "amountMinor", "currency")
  private val snapshotFields = intentFields + setOf("requestId", "revision", "outcome")

  fun identity(instance: UUID): ByteArray =
    providerWireMapper.writeValueAsBytes(mapOf("instanceId" to instance.toString()))

  fun instance(bytes: ByteArray): UUID = uuid(document(bytes, setOf("instanceId")).text("instanceId"))

  fun error(bytes: ByteArray): String = document(bytes, setOf("code")).text("code")

  fun submit(intent: ProviderIntent): ByteArray = providerWireMapper.writeValueAsBytes(fields(intent))

  fun intent(bytes: ByteArray): ProviderIntent = document(bytes, intentFields).toIntent()

  fun snapshot(value: PaymentObservation.Snapshot): ByteArray = providerWireMapper.writeValueAsBytes(
    fields(value.intent) + mapOf(
      "requestId" to value.requestId.value.toString(),
      "revision" to value.revision,
      "outcome" to value.outcome.name,
    ),
  )

  fun snapshot(bytes: ByteArray, request: ProviderRequestId, expected: ProviderIntent): PaymentObservation.Snapshot {
    val node = document(bytes, snapshotFields)
    val result = PaymentObservation.Snapshot(
      ProviderRequestId(uuid(node.text("requestId"))),
      node.integer("revision"),
      node.toIntent(),
      ProviderOutcome.valueOf(node.text("outcome")),
    )
    require(result.requestId == request && result.intent == expected)
    return result
  }

  fun uuid(value: String): UUID = UUID.fromString(value).also { require(it.toString() == value) }

  private fun fields(intent: ProviderIntent): Map<String, Any> = mapOf(
    "beneficiaryReference" to intent.beneficiaryReference,
    "amountMinor" to intent.amount.minorUnits,
    "currency" to intent.amount.currency.code,
  )
}

internal fun JsonNode.text(name: String): String = get(name).also { require(it.isTextual) }.textValue()

internal fun JsonNode.integer(name: String): Long =
  get(name).also { require(it.isIntegralNumber && it.canConvertToLong()) }.longValue()

private fun JsonNode.toIntent(): ProviderIntent = ProviderIntent(
  text("beneficiaryReference"),
  Money.ofMinorUnits(integer("amountMinor"), Currency.valueOf(text("currency"))),
)

internal fun document(bytes: ByteArray, names: Set<String>): JsonNode {
  require(bytes.size <= MAX_WIRE_BYTES)
  val node = providerWireMapper.readTree(bytes)
  require(node != null && node.isObject && node.fieldNames().asSequence().toSet() == names)
  return node
}
