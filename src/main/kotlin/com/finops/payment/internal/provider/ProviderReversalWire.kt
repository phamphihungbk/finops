package com.finops.payment.internal.provider

import com.finops.payment.ProviderRequestId
import com.finops.payment.internal.ProviderReversalConfirmation
import com.finops.shared.Currency
import com.finops.shared.Money

internal object ProviderReversalWire {
  private val fields = setOf("reversalId", "requestId", "amountMinor", "currency")

  fun encode(value: ProviderReversalConfirmation): ByteArray = providerWireMapper.writeValueAsBytes(
    mapOf(
      "reversalId" to value.reversalId.toString(),
      "requestId" to value.requestId.value.toString(),
      "amountMinor" to value.amount.minorUnits,
      "currency" to value.amount.currency.code,
    ),
  )

  fun decode(bytes: ByteArray, request: ProviderRequestId, amount: Money): ProviderReversalConfirmation {
    val node = document(bytes, fields)
    val terms = Money.ofMinorUnits(node.integer("amountMinor"), Currency.valueOf(node.text("currency")))
    val result = ProviderReversalConfirmation(
      ProviderWire.uuid(node.text("reversalId")),
      ProviderRequestId(ProviderWire.uuid(node.text("requestId"))),
      terms,
    )
    require(result.requestId == request && result.amount == amount)
    return result
  }
}
