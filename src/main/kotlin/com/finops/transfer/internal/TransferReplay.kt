package com.finops.transfer.internal

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import com.finops.transfer.Transfer
import com.finops.transfer.TransferCommand
import com.finops.transfer.TransferCreationResponse
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import org.springframework.http.HttpStatus

internal const val TRANSFERS_PATH = "/api/v1/transfers"
internal const val FINGERPRINT_VERSION: Short = 1
private const val FINGERPRINT_FIXED_BYTES = (3 * 2 + 1) * Long.SIZE_BYTES

internal data class TransferReplay(
  val key: UUID,
  val version: Short,
  val fingerprint: String,
  val response: TransferCreationResponse,
)

internal data class TransferCollision(val transfer: Transfer, val replay: TransferReplay?)

internal fun TransferCommand.fingerprint(version: Short): String {
  check(version == FINGERPRINT_VERSION) { "Unsupported transfer fingerprint version" }
  val currency = amount.currency.code.toByteArray(Charsets.US_ASCII)
  val payload = ByteBuffer.allocate(FINGERPRINT_FIXED_BYTES + currency.size)
    .putUuid(source.value)
    .putUuid(destination.value)
    .putLong(amount.minorUnits)
    .put(currency)
    .putUuid(reference)
    .array()
  val digest = MessageDigest.getInstance("SHA-256").digest(payload)
  return HexFormat.of().formatHex(digest)
}

private fun ByteBuffer.putUuid(id: UUID): ByteBuffer = putLong(id.mostSignificantBits).putLong(id.leastSignificantBits)

internal fun Transfer.snapshot(json: ObjectMapper): TransferCreationResponse {
  val body = try {
    json.writeValueAsString(response(command.source, command.destination, command.reference))
  } catch (failure: JsonProcessingException) {
    throw IllegalStateException("Could not encode transfer creation response", failure)
  }
  return TransferCreationResponse(HttpStatus.CREATED.value(), "$TRANSFERS_PATH/${id.value}", body)
}
