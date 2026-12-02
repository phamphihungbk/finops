package com.finops.shared.internal

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.finops.shared.Currency
import com.finops.shared.Money

internal class MoneyJson(private val mapper: ObjectMapper) {
  private val reader = mapper.reader().with(
    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
    DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
  )

  fun encode(money: Money): String = mapper.createObjectNode()
    .put("amount", money.decimalAmount())
    .put("currency", money.currency.code)
    .toString()

  fun decode(json: String): Money {
    val node = try {
      reader.readTree(json)
    } catch (failure: JsonProcessingException) {
      throw IllegalArgumentException("Invalid money JSON", failure)
    }
    val amount = node.path("amount")
    val currency = node.path("currency")
    require(node.isObject && node.size() == 2 && amount.isTextual && currency.isTextual) {
      "Expected an object with string amount and currency fields"
    }
    return Money.of(amount.asText(), Currency.fromCode(currency.asText()))
  }
}
