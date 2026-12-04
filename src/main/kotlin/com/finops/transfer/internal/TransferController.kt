package com.finops.transfer.internal

import com.fasterxml.jackson.databind.JsonNode
import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.shared.sqlState
import com.finops.transfer.TransferCommand
import com.finops.transfer.TransferId
import com.finops.transfer.TransferResult
import com.finops.transfer.TransferResult.Rejection
import com.finops.transfer.TransferService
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
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException

private const val KEY_HEADER = "Idempotency-Key"
private val uuidSyntax = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
private const val MAX_LIMIT = 100
private const val MAX_OFFSET = 10_000

internal fun HttpServletRequest.idempotencyKey(): UUID? = getHeaders(KEY_HEADER).toList().singleOrNull()
  ?.takeIf(uuidSyntax::matches)?.let(UUID::fromString)

internal data class TransferRequest(
  val sourceAccountId: UUID,
  val destinationAccountId: UUID,
  val amount: JsonNode,
  val currency: String,
  val reference: UUID,
) {
  fun toCommand(): TransferCommand {
    require(amount.isTextual)
    return TransferCommand(
      AccountId(sourceAccountId),
      AccountId(destinationAccountId),
      Money.of(amount.textValue(), Currency.fromCode(currency)),
      reference,
    )
  }
}

@RestController
@ConditionalOnProperty(name = ["finops.transfers.enabled"], havingValue = "true")
internal class TransferController(private val transfers: TransferService, private val queries: TransferQueries) {
  private val log = LoggerFactory.getLogger(javaClass)

  @PostMapping(TRANSFERS_PATH)
  fun post(
    @AuthenticationPrincipal principal: Jwt,
    @RequestBody request: TransferRequest,
    servletRequest: HttpServletRequest,
  ): ResponseEntity<*> {
    val actor = principal.customer()
    val key = servletRequest.idempotencyKey()
      ?: return problem(
        HttpStatus.BAD_REQUEST,
        "invalid-idempotency-key",
        "Exactly one UUID Idempotency-Key is required.",
      )
    val command = try {
      request.toCommand()
    } catch (_: IllegalArgumentException) {
      null
    } catch (_: ArithmeticException) {
      null
    }
    return when (val result = command?.let { transfers.execute(actor, it, key) }) {
      null -> invalidRequest()
      is TransferResult.Completed -> completed(result)
      is Rejection -> rejected(result)
    }
  }

  private fun completed(result: TransferResult.Completed): ResponseEntity<String> =
    ResponseEntity.status(result.response.status).location(URI.create(result.response.location))
      .contentType(MediaType.APPLICATION_JSON)
      .apply { if (result.replayed) header("Idempotency-Replayed", "true") }
      .body(result.response.body)

  @GetMapping("$TRANSFERS_PATH/{transferId}")
  fun detail(@AuthenticationPrincipal principal: Jwt, @PathVariable transferId: UUID): ResponseEntity<*> =
    queries.detail(TransferId(transferId), principal.customer())?.let { ResponseEntity.ok(it) }
      ?: problem(HttpStatus.NOT_FOUND, "transfer-not-found", "The transfer was not found.")

  @GetMapping("/api/v1/accounts/{accountId}/transfers")
  fun history(
    @AuthenticationPrincipal principal: Jwt,
    @PathVariable accountId: UUID,
    @RequestParam(defaultValue = "20") limit: Int,
    @RequestParam(defaultValue = "0") offset: Int,
  ): ResponseEntity<*> {
    val actor = principal.customer()
    if (limit !in 1..MAX_LIMIT || offset !in 0..MAX_OFFSET) return invalidRequest()
    return queries.history(AccountId(accountId), actor, limit, offset)?.let { ResponseEntity.ok(it) }
      ?: problem(HttpStatus.NOT_FOUND, "account-not-found", "The account was not found.")
  }

  @ExceptionHandler(HttpMessageNotReadableException::class, MethodArgumentTypeMismatchException::class)
  fun invalidRequest(): ResponseEntity<ProblemDetail> =
    problem(HttpStatus.BAD_REQUEST, "invalid-request", "The request does not match the transfer API contract.")

  @ExceptionHandler(DataAccessException::class, TransactionException::class, IllegalStateException::class)
  fun databaseFailure(failure: RuntimeException): ResponseEntity<ProblemDetail> {
    val state = failure.sqlState()
    log.error("Transfer operation failed ({})", failure.javaClass.simpleName)
    return if (state in setOf("40P01", "40001", "55P03")) {
      problem(
        HttpStatus.SERVICE_UNAVAILABLE,
        "transaction-unavailable",
        "The transfer operation is temporarily unavailable.",
      )
    } else {
      problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal-error", "The transfer operation could not be completed.")
    }
  }

  private fun Jwt.customer(): CustomerId =
    CustomerId.fromSubject(subject) ?: throw AccessDeniedException("A customer identity is required")

  private fun rejected(reason: Rejection): ResponseEntity<ProblemDetail> {
    val status = when (reason) {
      Rejection.SOURCE_NOT_FOUND -> HttpStatus.NOT_FOUND
      Rejection.RISK_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE
      Rejection.IDEMPOTENCY_KEY_MISMATCH, Rejection.CONFLICTING_REFERENCE -> HttpStatus.CONFLICT
      else -> HttpStatus.UNPROCESSABLE_ENTITY
    }
    val code = reason.name.lowercase(Locale.ROOT).replace('_', '-')
    val detail = when (reason) {
      Rejection.SOURCE_NOT_FOUND -> "The source account was not found."
      Rejection.CONFLICTING_REFERENCE -> "The business reference has already been used."
      Rejection.IDEMPOTENCY_KEY_MISMATCH -> "The idempotency key has already been used with a different request."
      else -> "The transfer could not be accepted."
    }
    return problem(status, code, detail)
  }

  private fun problem(status: HttpStatus, code: String, detail: String): ResponseEntity<ProblemDetail> {
    val body = ProblemDetail.forStatusAndDetail(status, detail).apply { type = URI.create("urn:finops:problem:$code") }
    return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body)
  }
}
