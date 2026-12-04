package com.finops.risk

import com.finops.shared.Money
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

internal const val WIRE_VERSION = 1

internal enum class RiskKind { TRANSFER, RESERVATION }

internal enum class RiskOutcome { ALLOW, DENY }

internal data class RiskTransfer(val source: UUID, val destination: UUID, val reference: UUID, val key: UUID)

internal data class RiskReservation(val payment: UUID, val source: UUID, val beneficiary: String)

internal data class RiskRequest(
  val version: Int,
  val kind: RiskKind,
  val amountMinor: Long,
  val currency: String,
  val fingerprint: String,
) {
  companion object {
    fun transfer(actor: UUID, amount: Money, command: RiskTransfer) = create(
      RiskKind.TRANSFER,
      amount,
      listOf(
        actor.toString(),
        command.source.toString(),
        command.destination.toString(),
        amount.minorUnits.toString(),
        amount.currency.code,
        command.reference.toString(),
        command.key.toString(),
      ),
    )

    fun reservation(actor: UUID, amount: Money, command: RiskReservation) = create(
      RiskKind.RESERVATION,
      amount,
      listOf(
        actor.toString(),
        command.payment.toString(),
        command.source.toString(),
        amount.minorUnits.toString(),
        amount.currency.code,
        command.beneficiary,
      ),
    )

    private fun create(kind: RiskKind, amount: Money, terms: List<String>): RiskRequest {
      val hash = MessageDigest.getInstance("SHA-256").digest(frame(listOf("finops-risk-command-v1", kind.name) + terms))
      return RiskRequest(WIRE_VERSION, kind, amount.minorUnits, amount.currency.code, HexFormat.of().formatHex(hash))
    }
  }
}

internal data class RiskEnvelope(
  val version: Int,
  val kind: RiskKind,
  val amountMinor: Long,
  val currency: String,
  val fingerprint: String,
  val decisionId: UUID,
  val keyId: UUID,
  val issuedAtMs: Long,
  val expiresAtMs: Long,
  val outcome: RiskOutcome,
  val tag: String,
) {
  fun authenticatedBytes() = frame(
    listOf(
      "finops-risk-decision-v1", decisionId.toString(), keyId.toString(), kind.name, amountMinor.toString(),
      currency, fingerprint, outcome.name, issuedAtMs.toString(), expiresAtMs.toString(),
    ),
  )
}

private fun frame(fields: List<String>) = fields.joinToString("") {
  "${it.toByteArray(Charsets.UTF_8).size}:$it"
}.toByteArray(Charsets.UTF_8)
