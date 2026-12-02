package com.finops.account.internal

import java.net.URI
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.HandlerMethodValidationException
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException

internal class AccountRequestException(val status: HttpStatus, val code: String) : RuntimeException(code)

@RestControllerAdvice(assignableTypes = [AccountController::class])
internal class AccountErrors {
  private val log = LoggerFactory.getLogger(javaClass)

  @ExceptionHandler(AccountRequestException::class)
  fun businessFailure(failure: AccountRequestException): ProblemDetail {
    val detail = when (failure.code) {
      "unsupported-currency" -> "The requested currency is unsupported."
      "account-not-found" -> "The account was not found."
      "invalid-account-transition" -> "The operation is invalid for the current account state."
      else -> error("Unmapped account request failure")
    }
    return problem(failure.status, failure.code, detail)
  }

  @ExceptionHandler(
    MethodArgumentNotValidException::class,
    HandlerMethodValidationException::class,
    HttpMessageNotReadableException::class,
    MethodArgumentTypeMismatchException::class,
  )
  fun invalidRequest(): ProblemDetail =
    problem(HttpStatus.BAD_REQUEST, "invalid-request", "The request does not match the account API contract.")

  @ExceptionHandler(DataAccessException::class, TransactionException::class)
  fun persistenceFailure(failure: RuntimeException): ProblemDetail {
    log.error("Account persistence failure ({})", failure.javaClass.simpleName)
    return problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal-error", "The account operation could not be completed.")
  }

  private fun problem(status: HttpStatus, code: String, detail: String): ProblemDetail =
    ProblemDetail.forStatusAndDetail(status, detail).apply { type = URI.create("urn:finops:problem:$code") }
}
