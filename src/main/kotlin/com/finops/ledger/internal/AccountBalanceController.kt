package com.finops.ledger.internal

import com.finops.account.AccountId
import com.finops.account.CustomerId
import java.net.URI
import java.util.UUID
import org.slf4j.LoggerFactory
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
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException

internal data class AccountBalanceResponse(
  val accountId: UUID,
  val currency: String,
  val bookedBalance: String,
  val availableBalance: String,
)

@RestController
internal class AccountBalanceController(private val balances: LedgerBalanceQuery) {
  private val log = LoggerFactory.getLogger(javaClass)

  @GetMapping("/api/v1/accounts/{accountId}/balance")
  fun get(@AuthenticationPrincipal principal: Jwt, @PathVariable accountId: UUID): ResponseEntity<*> {
    val customer =
      CustomerId.fromSubject(principal.subject) ?: throw AccessDeniedException("A customer identity is required")
    val balance = balances.findOwned(AccountId(accountId), customer)
      ?: return problem(HttpStatus.NOT_FOUND, "account-not-found", "The account was not found.")
    return ResponseEntity.ok(
      AccountBalanceResponse(
        balance.accountId.value,
        balance.booked.currency.code,
        balance.booked.decimalAmount(),
        balance.available.decimalAmount(),
      ),
    )
  }

  @ExceptionHandler(MethodArgumentTypeMismatchException::class)
  fun invalidRequest(): ResponseEntity<ProblemDetail> =
    problem(HttpStatus.BAD_REQUEST, "invalid-request", "The request does not match the account API contract.")

  @ExceptionHandler(BalanceIntegrityException::class, DataAccessException::class, TransactionException::class)
  fun balanceFailure(failure: RuntimeException): ResponseEntity<ProblemDetail> {
    log.error("Account balance read failed ({})", failure.javaClass.simpleName)
    return problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal-error", "The account operation could not be completed.")
  }

  private fun problem(status: HttpStatus, code: String, detail: String): ResponseEntity<ProblemDetail> {
    val body = ProblemDetail.forStatusAndDetail(status, detail).apply { type = URI.create("urn:finops:problem:$code") }
    return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body)
  }
}
