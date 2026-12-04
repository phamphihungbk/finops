package com.finops.transfer.internal

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.finops.shared.sqlState
import com.finops.transfer.TransferId
import jakarta.servlet.http.HttpServletRequest
import java.net.URI
import java.util.Locale
import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException

private const val REASON_LIMIT = 250

@RestController
@ConditionalOnProperty(name = ["finops.transfers.reversals.enabled"], havingValue = "true")
internal class TransferReversalController(private val reversals: TransferReversalService, json: ObjectMapper) {
  private val log = LoggerFactory.getLogger(javaClass)
  private val requestReader = json.readerFor(JsonNode::class.java).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

  @PostMapping(
    "$TRANSFERS_PATH/{transferId}/reversals",
    consumes = [MediaType.APPLICATION_JSON_VALUE, "application/*+json"],
  )
  fun post(
    @AuthenticationPrincipal principal: Jwt,
    @PathVariable transferId: UUID,
    servletRequest: HttpServletRequest,
  ): ResponseEntity<*> {
    val actor = principal.reversalAdmin()
    val key = servletRequest.idempotencyKey() ?: return problem(
      HttpStatus.BAD_REQUEST,
      "invalid-idempotency-key",
      "Exactly one UUID Idempotency-Key is required.",
    )
    val reason = readReason(servletRequest)
    val result = reason?.takeIf(::validReason)?.let { reversals.execute(actor, TransferId(transferId), key, it) }
    return when (result) {
      null -> invalidRequest()
      is ReversalResult.Completed -> ResponseEntity.status(HttpStatus.CREATED)
        .apply { if (result.replayed) header("Idempotency-Replayed", "true") }
        .body(result.response)
      is ReversalResult.Rejected -> rejected(result)
    }
  }

  private fun readReason(request: HttpServletRequest): String? = try {
    val body: JsonNode? = requestReader.readValue(request.inputStream)
    body?.get("reason")?.takeIf(JsonNode::isTextual)?.textValue()?.trim()
  } catch (_: JsonProcessingException) {
    null
  }

  @ExceptionHandler(MethodArgumentTypeMismatchException::class)
  fun invalidRequest(): ResponseEntity<ProblemDetail> = problem(
    HttpStatus.BAD_REQUEST,
    "invalid-request",
    "Provide a valid JSON object with a reason of 1 to 250 characters after trimming.",
  )

  @ExceptionHandler(DataAccessException::class, TransactionException::class, IllegalStateException::class)
  fun databaseFailure(failure: RuntimeException): ResponseEntity<ProblemDetail> {
    log.error("Transfer reversal failed ({})", failure.javaClass.simpleName)
    return if (failure.sqlState() in setOf("40P01", "40001", "55P03")) {
      problem(HttpStatus.SERVICE_UNAVAILABLE, "transaction-unavailable", "The operation is temporarily unavailable.")
    } else {
      problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal-error", "The reversal could not be completed.")
    }
  }

  private fun Jwt.reversalAdmin(): ReversalAdmin {
    val issuer = claims["iss"]?.toString()?.takeIf(String::isNotBlank)
    val subject = subject?.takeIf(String::isNotBlank)
    if (issuer == null || subject == null) throw AccessDeniedException("An admin identity is required")
    return ReversalAdmin(issuer, subject)
  }

  private fun validReason(reason: String): Boolean = reason.codePointCount(0, reason.length) in 1..REASON_LIMIT &&
    reason.codePoints().noneMatch { it == 0 || it in Character.MIN_SURROGATE.code..Character.MAX_SURROGATE.code }

  private fun rejected(reason: ReversalResult.Rejected): ResponseEntity<ProblemDetail> {
    val status = when (reason) {
      ReversalResult.Rejected.TRANSFER_NOT_FOUND -> HttpStatus.NOT_FOUND
      ReversalResult.Rejected.ALREADY_REVERSED,
      ReversalResult.Rejected.IDEMPOTENCY_KEY_MISMATCH,
      -> HttpStatus.CONFLICT
      else -> HttpStatus.UNPROCESSABLE_ENTITY
    }
    return problem(status, reason.name.lowercase(Locale.ROOT).replace('_', '-'), "The reversal could not be accepted.")
  }

  private fun problem(status: HttpStatus, code: String, detail: String): ResponseEntity<ProblemDetail> {
    val body = ProblemDetail.forStatusAndDetail(status, detail).apply { type = URI.create("urn:finops:problem:$code") }
    return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body)
  }
}
