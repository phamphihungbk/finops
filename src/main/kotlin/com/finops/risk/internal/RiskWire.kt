package com.finops.risk.internal

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.MapperFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.kotlinModule

internal const val RISK_PATH = "/v1/decisions"
internal const val MAX_RISK_BODY = 4096
internal val riskJson = JsonMapper.builder()
  .addModule(kotlinModule())
  .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
  .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
  .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
  .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
  .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
  .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
  .build()

internal val tagPattern = Regex("[0-9a-f]{64}")
