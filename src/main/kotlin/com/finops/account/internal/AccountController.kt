package com.finops.account.internal

import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.shared.Currency
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import java.net.URI
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

private const val ACCOUNTS_PATH = "/api/v1/accounts"
private const val MAX_PAGE_SIZE = 100L
private const val MAX_OFFSET = 10_000L

internal data class CreateAccountRequest(
  @field:NotBlank
  @field:Pattern(regexp = "[A-Z]{3}")
  val currency: String?,
)

internal data class AccountResponse(
  val id: UUID,
  val customerId: UUID,
  val currency: String,
  val status: String,
  val createdAt: Instant,
  val updatedAt: Instant,
)

internal data class AccountPage(
  val items: List<AccountResponse>,
  val limit: Int,
  val offset: Int,
  val hasMore: Boolean,
)

@RestController
@RequestMapping(ACCOUNTS_PATH)
internal class AccountController(private val accounts: AccountService) {
  @PostMapping
  fun open(
    @AuthenticationPrincipal principal: Jwt,
    @Valid @RequestBody request: CreateAccountRequest,
  ): ResponseEntity<AccountResponse> {
    if (request.currency != Currency.EUR.code) {
      throw AccountRequestException(HttpStatus.UNPROCESSABLE_ENTITY, "unsupported-currency")
    }
    val account = accounts.open(principal.customerId(), Currency.EUR)
    return ResponseEntity.created(URI.create("$ACCOUNTS_PATH/${account.id.value}")).body(account.toResponse())
  }

  @GetMapping("/{accountId}")
  fun get(@AuthenticationPrincipal principal: Jwt, @PathVariable accountId: UUID): AccountResponse =
    accounts.findOwned(AccountId(accountId), principal.customerId())?.toResponse()
      ?: throw AccountRequestException(HttpStatus.NOT_FOUND, "account-not-found")

  @GetMapping
  fun list(
    @AuthenticationPrincipal principal: Jwt,
    @RequestParam(defaultValue = "20") @Min(1) @Max(MAX_PAGE_SIZE) limit: Int,
    @RequestParam(defaultValue = "0") @Min(0) @Max(MAX_OFFSET) offset: Int,
  ): AccountPage {
    val page = accounts.listOwned(principal.customerId(), offset, limit + 1)
    return AccountPage(page.take(limit).map { it.toResponse() }, limit, offset, page.size > limit)
  }

  @PostMapping("/{accountId}/activate")
  fun activate(@PathVariable accountId: UUID): AccountResponse = transition(accountId, AccountAction.ACTIVATE)

  @PostMapping("/{accountId}/block")
  fun block(@PathVariable accountId: UUID): AccountResponse = transition(accountId, AccountAction.BLOCK)

  @PostMapping("/{accountId}/unblock")
  fun unblock(@PathVariable accountId: UUID): AccountResponse = transition(accountId, AccountAction.UNBLOCK)

  private fun transition(id: UUID, action: AccountAction): AccountResponse =
    when (val result = accounts.transition(AccountId(id), action)) {
      is AccountTransitionResult.Updated -> result.account.toResponse()
      AccountTransitionResult.NotFound -> throw AccountRequestException(HttpStatus.NOT_FOUND, "account-not-found")
      AccountTransitionResult.InvalidTransition ->
        throw AccountRequestException(HttpStatus.CONFLICT, "invalid-account-transition")
    }

  private fun Jwt.customerId(): CustomerId {
    val id = subject?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    if (id == null || !id.toString().equals(subject, ignoreCase = true)) {
      throw AccessDeniedException("A customer identity is required")
    }
    return CustomerId(id)
  }

  private fun Account.toResponse() = AccountResponse(
    id.value,
    customerId.value,
    currency.code,
    status.name,
    createdAt,
    updatedAt,
  )
}
