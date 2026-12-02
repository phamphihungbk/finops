package com.finops.account.internal

import com.fasterxml.jackson.databind.JsonNode
import com.finops.PostgresTestConfiguration
import com.finops.account.AccountId
import com.finops.ledger.FundingResult
import com.finops.ledger.LedgerService
import com.finops.shared.Currency
import com.finops.shared.Money
import com.nimbusds.jose.jwk.source.ImmutableSecret
import com.nimbusds.jose.proc.SecurityContext
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.context.annotation.Import
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.oauth2.jose.jws.MacAlgorithm
import org.springframework.security.oauth2.jwt.JwsHeader
import org.springframework.security.oauth2.jwt.JwtClaimsSet
import org.springframework.security.oauth2.jwt.JwtEncoderParameters
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener
import org.springframework.transaction.support.AbstractPlatformTransactionManager

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class)
class AccountApiIntegrationTest @Autowired constructor(
  private val http: TestRestTemplate,
  private val ledger: LedgerService,
  private val jdbc: JdbcTemplate,
  private val manager: AbstractPlatformTransactionManager,
  @Value("\${finops.auth.local-key}") encodedKey: String,
) {
  private val encoder = NimbusJwtEncoder(ImmutableSecret<SecurityContext>(Base64.getDecoder().decode(encodedKey)))
  private val root = "/api/v1/accounts"
  private val owner = UUID.randomUUID().toString()
  private val customer = token(owner)
  private val other = token(UUID.randomUUID().toString())
  private val admin = token("account-operator", scope = "accounts:admin")

  @Test
  fun `create derives ownership from the token and owner can retrieve the account`() {
    val result = request(HttpMethod.POST, root, customer, """{"currency":"EUR","customerId":"${UUID.randomUUID()}"}""")
    assertThat(result.statusCode).isEqualTo(HttpStatus.CREATED)
    val body = requireNotNull(result.body)
    val path = "$root/${body.path("id").asText()}"
    assertThat(result.headers.location?.path).isEqualTo(path)
    assertThat(body.path("customerId").asText()).isEqualTo(owner)
    assertThat(body.path("status").asText()).isEqualTo("PENDING")
    assertThat(body.path("currency").asText()).isEqualTo("EUR")
    assertThat(Instant.parse(body.path("createdAt").asText())).isEqualTo(Instant.parse(body.path("updatedAt").asText()))
    assertThat(request(HttpMethod.GET, path, customer).body).isEqualTo(body)
  }

  @Test
  fun `list returns only owned accounts and reports the next page`() {
    val first = openAccount()
    val second = openAccount()
    assertThat(request(HttpMethod.POST, root, other, """{"currency":"EUR"}""").statusCode).isEqualTo(HttpStatus.CREATED)

    val page = requireNotNull(request(HttpMethod.GET, "$root?limit=1", customer).body)
    val next = requireNotNull(request(HttpMethod.GET, "$root?limit=1&offset=1", customer).body)
    assertThat(page.path("items").map { it.path("id").asText() }).containsExactly(second.substringAfterLast('/'))
    assertThat(next.path("items").map { it.path("id").asText() }).containsExactly(first.substringAfterLast('/'))
    assertThat(page.path("hasMore").asBoolean()).isTrue()
    assertThat(next.path("hasMore").asBoolean()).isFalse()
  }

  @Test
  fun `other owners see the same response as a missing account`() {
    val path = openAccount()
    val hidden = request(HttpMethod.GET, path, other)
    val missing = request(HttpMethod.GET, "$root/${UUID.randomUUID()}", other)
    assertProblem(hidden, HttpStatus.NOT_FOUND, "account-not-found")
    assertProblem(missing, HttpStatus.NOT_FOUND, "account-not-found")
    assertThat(hidden.body?.path("detail")).isEqualTo(missing.body?.path("detail"))
  }

  @Test
  fun `admin alone can activate block and unblock and closure is disabled`() {
    val path = openAccount()
    assertProblem(request(HttpMethod.POST, "$path/activate", customer), HttpStatus.FORBIDDEN, "access-denied")
    assertProblem(
      request(HttpMethod.POST, "$path/block", admin),
      HttpStatus.CONFLICT,
      "invalid-account-transition",
    )
    assertState(request(HttpMethod.POST, "$path/activate", admin), "ACTIVE")
    assertState(request(HttpMethod.POST, "$path/block", admin), "BLOCKED")
    assertProblem(request(HttpMethod.POST, "$path/unblock", customer), HttpStatus.FORBIDDEN, "access-denied")
    assertState(request(HttpMethod.POST, "$path/unblock", admin), "ACTIVE")
    assertProblem(request(HttpMethod.POST, "$path/close", admin), HttpStatus.FORBIDDEN, "access-denied")
    assertProblem(request(HttpMethod.GET, path, admin), HttpStatus.FORBIDDEN, "access-denied")
    assertState(request(HttpMethod.GET, path, customer), "ACTIVE")
  }

  @Test
  fun `bearer verification rejects missing expired invalid and wrong audience tokens`() {
    val invalidSignature = customer.substringBeforeLast('.') + ".AAAA"
    val invalidTokens = listOf(
      null,
      "broken",
      invalidSignature,
      token(owner, audience = "other"),
      token(owner, secondsToExpiry = -120),
    )
    for (invalid in invalidTokens) {
      val response = request(HttpMethod.GET, root, invalid)
      assertProblem(response, HttpStatus.UNAUTHORIZED, "authentication-required")
      assertThat(response.headers.getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer")
    }
    assertProblem(request(HttpMethod.GET, root, token("not-a-uuid")), HttpStatus.FORBIDDEN, "access-denied")
  }

  @Test
  fun `invalid inputs and unsupported currencies use safe problem responses`() {
    for (body in listOf("{}", "{", """{"currency":"eur"}""", """{"currency":""}""")) {
      assertProblem(request(HttpMethod.POST, root, customer, body), HttpStatus.BAD_REQUEST, "invalid-request")
    }
    for (code in listOf("USD", "JPY", "KWD")) {
      assertProblem(
        request(HttpMethod.POST, root, customer, """{"currency":"$code"}"""),
        HttpStatus.UNPROCESSABLE_ENTITY,
        "unsupported-currency",
      )
    }
    for (path in listOf("$root/not-a-uuid", "$root?limit=101", "$root?offset=-1")) {
      assertProblem(request(HttpMethod.GET, path, customer), HttpStatus.BAD_REQUEST, "invalid-request")
    }
  }

  @Test
  fun `customers have no funding or generic journal posting endpoint`() {
    val path = openAccount()
    for (endpoint in listOf("$path/fund", "/api/v1/ledger/journal-entries")) {
      assertProblem(request(HttpMethod.POST, endpoint, customer), HttpStatus.FORBIDDEN, "access-denied")
    }
  }

  @Test
  fun `owner reads zero and funded balances with exact decimals even when blocked`() {
    val path = openAccount()
    val id = UUID.fromString(path.substringAfterLast('/'))
    val endpoint = "$path/balance"
    assertBalance(request(HttpMethod.GET, endpoint, customer), id, "0.00")
    assertState(request(HttpMethod.POST, "$path/activate", admin), "ACTIVE")
    assertThat(ledger.fund(AccountId(id), Money.of("123.45", Currency.EUR), UUID.randomUUID()))
      .isInstanceOf(FundingResult.Posted::class.java)
    assertState(request(HttpMethod.POST, "$path/block", admin), "BLOCKED")
    assertBalance(request(HttpMethod.GET, endpoint, customer), id, "123.45")
  }

  @Test
  fun `balance requires customer scope and hides accounts from other owners`() {
    val path = "${openAccount()}/balance"
    assertProblem(request(HttpMethod.GET, path, null), HttpStatus.UNAUTHORIZED, "authentication-required")
    assertProblem(request(HttpMethod.GET, path, admin), HttpStatus.FORBIDDEN, "access-denied")
    assertProblem(request(HttpMethod.GET, path, token("not-a-uuid")), HttpStatus.FORBIDDEN, "access-denied")
    assertProblem(request(HttpMethod.POST, path, customer), HttpStatus.FORBIDDEN, "access-denied")
    assertProblem(
      request(HttpMethod.GET, "$root/not-a-uuid/balance", customer),
      HttpStatus.BAD_REQUEST,
      "invalid-request",
    )
    val hidden = request(HttpMethod.GET, path, other)
    val missing = request(HttpMethod.GET, "$root/${UUID.randomUUID()}/balance", other)
    assertProblem(hidden, HttpStatus.NOT_FOUND, "account-not-found")
    assertProblem(missing, HttpStatus.NOT_FOUND, "account-not-found")
    assertThat(hidden.body?.path("detail")).isEqualTo(missing.body?.path("detail"))
  }

  @Test
  fun `a funded account with a missing projection returns a safe integrity error`() {
    val path = openAccount()
    val id = UUID.fromString(path.substringAfterLast('/'))
    assertState(request(HttpMethod.POST, "$path/activate", admin), "ACTIVE")
    val result = ledger.fund(AccountId(id), Money.of("12.34", Currency.EUR), UUID.randomUUID()) as FundingResult.Posted
    val liability = requireNotNull(ledger.findJournal(result.journalId)).postings.last().ledgerAccountId.value
    jdbc.update("delete from finops.ledger_account_balance where ledger_account_id = ?", liability)
    try {
      assertProblem(
        request(HttpMethod.GET, "$path/balance", customer),
        HttpStatus.INTERNAL_SERVER_ERROR,
        "internal-error",
      )
    } finally {
      jdbc.update("insert into finops.ledger_account_balance values (?, 1234, now())", liability)
    }
  }

  @Test
  fun `transfer HTTP commits and exposes only owned accounts and authorized history`() {
    val source = activatedAccount(customer)
    val recipient = activatedAccount(other)
    fund(source)
    val body = transferBody(source, recipient)
    val created = request(HttpMethod.POST, "/api/v1/transfers", customer, body)
    assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
    assertThat(created.body?.path("amount")?.textValue()).isEqualTo("30.00")
    assertThat(created.body?.path("status")?.textValue()).isEqualTo("COMPLETED")
    assertBalance(request(HttpMethod.GET, "$source/balance", customer), pathId(source), "70.00")
    assertBalance(request(HttpMethod.GET, "$recipient/balance", other), pathId(recipient), "30.00")
    val detail = checkNotNull(created.headers.location).path
    assertThat(request(HttpMethod.GET, detail, customer).body?.path("destinationAccountId")?.isNull).isTrue()
    val incoming = request(HttpMethod.GET, detail, other)
    assertThat(incoming.statusCode).isEqualTo(HttpStatus.OK)
    assertThat(incoming.body?.path("sourceAccountId")?.isNull).isTrue()
    assertThat(incoming.body?.path("reference")?.isNull).isTrue()
    assertProblem(
      request(HttpMethod.GET, detail, token(UUID.randomUUID().toString())),
      HttpStatus.NOT_FOUND,
      "transfer-not-found",
    )
    assertProblem(request(HttpMethod.GET, "$source/transfers", other), HttpStatus.NOT_FOUND, "account-not-found")
    val next = request(HttpMethod.POST, "/api/v1/transfers", customer, transferBody(source, recipient))
    assertThat(next.statusCode).isEqualTo(HttpStatus.CREATED)
    val page = request(HttpMethod.GET, "$recipient/transfers?limit=1", other).body
    val later = request(HttpMethod.GET, "$recipient/transfers?limit=1&offset=1", other).body
    assertThat(page?.path("hasMore")?.asBoolean()).isTrue()
    assertThat(page?.path("items")?.get(0)?.path("id")).isEqualTo(next.body?.path("id"))
    assertThat(later?.path("items")?.get(0)?.path("id")).isEqualTo(created.body?.path("id"))
    assertThat(later?.path("items")?.get(0)?.path("direction")?.asText()).isEqualTo("INCOMING")
  }

  @Test
  fun `transfer HTTP validates identity exact amounts and sufficient funds`() {
    val source = activatedAccount(customer)
    val destination = activatedAccount(other)
    fund(source)
    val endpoint = "/api/v1/transfers"
    val body = transferBody(source, destination)
    assertProblem(request(HttpMethod.POST, endpoint, null, body), HttpStatus.UNAUTHORIZED, "authentication-required")
    assertProblem(request(HttpMethod.POST, endpoint, admin, body), HttpStatus.FORBIDDEN, "access-denied")
    assertProblem(request(HttpMethod.POST, endpoint, other, body), HttpStatus.NOT_FOUND, "source-not-found")
    assertProblem(
      request(HttpMethod.POST, endpoint, customer, body.replace("\"30.00\"", "30")),
      HttpStatus.BAD_REQUEST,
      "invalid-request",
    )
    assertProblem(
      request(HttpMethod.POST, endpoint, customer, body.replace("30.00", "0.001")),
      HttpStatus.BAD_REQUEST,
      "invalid-request",
    )
    assertProblem(
      request(HttpMethod.POST, endpoint, customer, body.replace("30.00", "0.00")),
      HttpStatus.UNPROCESSABLE_ENTITY,
      "invalid-amount",
    )
    assertProblem(
      request(HttpMethod.POST, endpoint, customer, body.replace("30.00", "101.00")),
      HttpStatus.UNPROCESSABLE_ENTITY,
      "insufficient-funds",
    )
  }

  @Test
  fun `transfer HTTP replays the original success after a lost response and distinguishes conflicts`() {
    val source = activatedAccount(customer)
    val destination = activatedAccount(other)
    fund(source)
    val endpoint = "/api/v1/transfers"
    val body = transferBody(source, destination)
    val key = UUID.randomUUID().toString()
    val first = request(HttpMethod.POST, endpoint, customer, body, listOf(key))
    assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
    assertThat(first.headers.getFirst("Idempotency-Replayed")).isNull()
    assertState(request(HttpMethod.POST, "$source/block", admin), "BLOCKED")
    val replay = request(HttpMethod.POST, endpoint, customer, body.replace("30.00", "30"), listOf(key))
    assertThat(replay.statusCode).isEqualTo(first.statusCode)
    assertThat(replay.headers.location).isEqualTo(first.headers.location)
    assertThat(replay.body).isEqualTo(first.body)
    assertThat(replay.headers.getFirst("Idempotency-Replayed")).isEqualTo("true")
    assertProblem(
      request(HttpMethod.POST, endpoint, customer, body.replace("30.00", "31.00"), listOf(key)),
      HttpStatus.CONFLICT,
      "idempotency-key-mismatch",
    )
    assertProblem(request(HttpMethod.POST, endpoint, customer, body), HttpStatus.CONFLICT, "conflicting-reference")
    assertProblem(
      request(HttpMethod.POST, endpoint, other, body, listOf(key)),
      HttpStatus.NOT_FOUND,
      "source-not-found",
    )
    assertBalance(request(HttpMethod.GET, "$source/balance", customer), pathId(source), "70.00")
    assertBalance(request(HttpMethod.GET, "$destination/balance", other), pathId(destination), "30.00")
  }

  @Test
  fun `missing repeated joined and malformed keys return a header error`() {
    val source = activatedAccount(customer)
    val destination = activatedAccount(other)
    val body = transferBody(source, destination)
    val key = UUID.randomUUID().toString()
    val starts = AtomicInteger()
    val listeners = manager.transactionExecutionListeners.toList()
    manager.setTransactionExecutionListeners(
      listeners + object : TransactionExecutionListener {
        override fun beforeBegin(transaction: TransactionExecution) {
          if (transaction.transactionName == "internal-transfer") starts.incrementAndGet()
        }
      },
    )
    try {
      for (keys in listOf(emptyList(), listOf(key, key), listOf("$key,$key"), listOf("1-1-1-1-1"))) {
        val response = request(HttpMethod.POST, "/api/v1/transfers", customer, body, keys)
        assertProblem(response, HttpStatus.BAD_REQUEST, "invalid-idempotency-key")
      }
      assertThat(starts.get()).isZero()
    } finally {
      manager.setTransactionExecutionListeners(listeners)
    }
    assertProblem(
      request(HttpMethod.GET, "$source/transfers?offset=10001", customer),
      HttpStatus.BAD_REQUEST,
      "invalid-request",
    )
  }

  @Test
  fun `same key rechecks funds after an insufficient funds rejection`() {
    val source = activatedAccount(customer)
    val destination = activatedAccount(other)
    val body = transferBody(source, destination)
    val keys = listOf(UUID.randomUUID().toString())
    val endpoint = "/api/v1/transfers"
    assertProblem(
      request(HttpMethod.POST, endpoint, customer, body, keys),
      HttpStatus.UNPROCESSABLE_ENTITY,
      "insufficient-funds",
    )
    fund(source)
    val completed = request(HttpMethod.POST, endpoint, customer, body, keys)
    assertThat(completed.statusCode).isEqualTo(HttpStatus.CREATED)
    assertThat(completed.headers.getFirst("Idempotency-Replayed")).isNull()
    assertBalance(request(HttpMethod.GET, "$source/balance", customer), pathId(source), "70.00")
    assertBalance(request(HttpMethod.GET, "$destination/balance", other), pathId(destination), "30.00")
  }

  @Test
  fun `exhausted transfer retries return a sanitized unavailable problem`() {
    val source = activatedAccount(customer)
    val destination = activatedAccount(other)
    fund(source)
    val reference = UUID.randomUUID()
    val body = transferBody(source, destination, reference)
    jdbc.execute(
      """
      create function finops.test_abort_http_transfer() returns trigger language plpgsql as $$
      begin
        if new.business_reference = '$reference' then
          raise exception 'Internal failure detail' using errcode = '40001';
        end if;
        return null;
      end;
      $$;
      create constraint trigger test_abort_http_transfer after insert on finops.transfer
        deferrable initially deferred for each row execute function finops.test_abort_http_transfer();
      """.trimIndent(),
    )
    try {
      val response = request(HttpMethod.POST, "/api/v1/transfers", customer, body)
      assertProblem(response, HttpStatus.SERVICE_UNAVAILABLE, "transaction-unavailable")
      assertThat(response.body.toString()).doesNotContain("Internal failure detail")
      assertBalance(request(HttpMethod.GET, "$source/balance", customer), pathId(source), "100.00")
      assertBalance(request(HttpMethod.GET, "$destination/balance", other), pathId(destination), "0.00")
    } finally {
      jdbc.execute("drop trigger test_abort_http_transfer on finops.transfer")
      jdbc.execute("drop function finops.test_abort_http_transfer()")
    }
  }

  @Test
  fun `successful admin reversal replays and participants see only the timestamp`() {
    val source = activatedAccount(customer)
    val destination = activatedAccount(other)
    fund(source)
    val body = transferBody(source, destination)
    val keys = listOf(UUID.randomUUID().toString())
    val created = request(HttpMethod.POST, "/api/v1/transfers", customer, body, keys)
    val detail = checkNotNull(created.headers.location).path
    val reversalKeys = listOf(UUID.randomUUID().toString())
    val reversal = request(HttpMethod.POST, "$detail/reversals", admin, """{"reason":" Correction "}""", reversalKeys)
    assertThat(reversal.statusCode).isEqualTo(HttpStatus.CREATED)
    assertThat(reversal.headers.getFirst("Idempotency-Replayed")).isNull()
    val result = checkNotNull(reversal.body)
    val reversedAt = result.path("reversedAt").asText()
    assertThat(reversedAt).isNotBlank()
    val audit = jdbc.queryForMap(
      "select admin_issuer, admin_subject, reason from finops.transfer_reversal where id = ?",
      UUID.fromString(result.path("id").asText()),
    )
    assertThat(audit).containsEntry("admin_subject", "account-operator")
      .containsEntry("admin_issuer", "urn:finops:local").containsEntry("reason", "Correction")
    val replay = request(HttpMethod.POST, "$detail/reversals", admin, """{"reason":"Correction"}""", reversalKeys)
    assertThat(replay.statusCode).isEqualTo(HttpStatus.CREATED)
    assertThat(replay.headers.getFirst("Idempotency-Replayed")).isEqualTo("true")
    assertThat(replay.body).isEqualTo(result)
    val deniedReplay = request(
      HttpMethod.POST,
      "$detail/reversals",
      customer,
      """{"reason":"Correction"}""",
      reversalKeys,
    )
    assertProblem(deniedReplay, HttpStatus.FORBIDDEN, "access-denied")
    assertParticipantReversalViews(detail, source, destination, reversedAt)
    assertThat(request(HttpMethod.POST, "/api/v1/transfers", customer, body, keys).body).isEqualTo(created.body)
  }

  private fun assertParticipantReversalViews(detail: String, source: String, destination: String, reversedAt: String) {
    listOf(customer to source, other to destination).forEach { (viewer, account) ->
      val view = checkNotNull(request(HttpMethod.GET, detail, viewer).body)
      val history = checkNotNull(request(HttpMethod.GET, "$account/transfers?limit=1&offset=0", viewer).body)
      listOf(view, history.path("items").path(0)).forEach {
        assertThat(it.path("reversedAt").asText()).isEqualTo(reversedAt)
        assertThat(it.toString()).doesNotContain("account-operator", "Correction")
      }
      assertThat(view.path(if (viewer == customer) "destinationAccountId" else "sourceAccountId").isNull).isTrue()
    }
    val stranger = token(UUID.randomUUID().toString())
    assertProblem(request(HttpMethod.GET, detail, stranger), HttpStatus.NOT_FOUND, "transfer-not-found")
  }

  @Test
  fun `reversal rejects unauthorized callers and invalid reasons or keys`() {
    val path = "/api/v1/transfers/${UUID.randomUUID()}/reversals"
    val valid = """{"reason":"Correction"}"""
    assertProblem(request(HttpMethod.POST, path, null, valid), HttpStatus.UNAUTHORIZED, "authentication-required")
    assertProblem(request(HttpMethod.POST, path, customer, valid), HttpStatus.FORBIDDEN, "access-denied")
    val blankAdmin = token(" ", scope = "accounts:admin")
    assertProblem(request(HttpMethod.POST, path, blankAdmin, valid), HttpStatus.FORBIDDEN, "access-denied")
    val starts = AtomicInteger()
    val listeners = manager.transactionExecutionListeners.toList()
    manager.setTransactionExecutionListeners(
      listeners + object : TransactionExecutionListener {
        override fun beforeBegin(transaction: TransactionExecution) {
          if (transaction.transactionName == "transfer-reversal") starts.incrementAndGet()
        }
      },
    )
    try {
      assertInvalidReversalInputs(path, valid)
      assertThat(starts.get()).isZero()
      val boundary = """{"reason":" ${"x".repeat(250)} "}"""
      assertProblem(request(HttpMethod.POST, path, admin, boundary), HttpStatus.NOT_FOUND, "transfer-not-found")
      assertThat(starts.get()).isEqualTo(1)
    } finally {
      manager.setTransactionExecutionListeners(listeners)
    }
  }

  @Test
  fun `trailing reversal input is rejected before the transaction starts`() {
    val source = activatedAccount(customer)
    val destination = activatedAccount(other)
    fund(source)
    val created = request(HttpMethod.POST, "/api/v1/transfers", customer, transferBody(source, destination))
    val path = "${checkNotNull(created.headers.location).path}/reversals"
    val reason = """{"reason":"Correction"}"""
    val keys = listOf(UUID.randomUUID().toString())
    val starts = AtomicInteger()
    val listeners = manager.transactionExecutionListeners.toList()
    manager.setTransactionExecutionListeners(
      listeners + object : TransactionExecutionListener {
        override fun beforeBegin(transaction: TransactionExecution) {
          if (transaction.transactionName == "transfer-reversal") starts.incrementAndGet()
        }
      },
    )
    try {
      for (suffix in listOf(" trailing", """ {"reason":"Another document"}""")) {
        val response = request(HttpMethod.POST, path, admin, reason + suffix, keys)
        assertProblem(response, HttpStatus.BAD_REQUEST, "invalid-request")
      }
      assertThat(starts.get()).isZero()
      val valid = request(HttpMethod.POST, path, admin, reason + " \n\t", keys)
      assertThat(valid.statusCode).isEqualTo(HttpStatus.CREATED)
      assertThat(valid.headers.getFirst("Idempotency-Replayed")).isNull()
      assertThat(starts.get()).isEqualTo(1)
    } finally {
      manager.setTransactionExecutionListeners(listeners)
    }
  }

  private fun assertInvalidReversalInputs(path: String, valid: String) {
    val key = UUID.randomUUID().toString()
    listOf(emptyList(), listOf("invalid"), listOf(key, key), listOf("$key,$key")).forEach { keys ->
      assertProblem(
        request(HttpMethod.POST, path, admin, valid, keys),
        HttpStatus.BAD_REQUEST,
        "invalid-idempotency-key",
      )
    }
    listOf("{}", """{"reason":42}""", """{"reason":" "}""", """{"reason":"${"x".repeat(251)}"}""").forEach { body ->
      assertProblem(request(HttpMethod.POST, path, admin, body), HttpStatus.BAD_REQUEST, "invalid-request")
    }
  }

  private fun activatedAccount(bearer: String): String {
    val opened = request(HttpMethod.POST, root, bearer, """{"currency":"EUR"}""")
    val path = checkNotNull(opened.headers.location).path
    assertState(request(HttpMethod.POST, "$path/activate", admin), "ACTIVE")
    return path
  }

  private fun fund(path: String) {
    val result = ledger.fund(AccountId(pathId(path)), Money.of("100.00", Currency.EUR), UUID.randomUUID())
    assertThat(result).isInstanceOf(FundingResult.Posted::class.java)
  }

  private fun transferBody(source: String, destination: String, reference: UUID = UUID.randomUUID()): String =
    """{"sourceAccountId":"${pathId(source)}","destinationAccountId":"${pathId(destination)}",
      "amount":"30.00","currency":"EUR","reference":"$reference"}"""

  private fun pathId(account: String): UUID = UUID.fromString(account.substringAfterLast('/'))

  private fun assertBalance(response: ResponseEntity<JsonNode>, id: UUID, amount: String) {
    assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
    assertThat(response.body?.path("accountId")?.asText()).isEqualTo(id.toString())
    assertThat(response.body?.path("currency")?.asText()).isEqualTo("EUR")
    assertThat(response.body?.path("bookedBalance")?.isTextual).isTrue()
    assertThat(response.body?.path("bookedBalance")?.asText()).isEqualTo(amount)
    assertThat(response.body?.path("availableBalance")?.asText()).isEqualTo(amount)
    assertThat(response.body?.has("reservedBalance")).isFalse()
  }

  private fun openAccount(): String {
    val response = request(HttpMethod.POST, root, customer, """{"currency":"EUR"}""")
    assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
    return requireNotNull(response.headers.location).path
  }

  private fun assertState(response: ResponseEntity<JsonNode>, state: String) {
    assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
    assertThat(response.body?.path("status")?.asText()).isEqualTo(state)
  }

  private fun assertProblem(response: ResponseEntity<JsonNode>, status: HttpStatus, code: String) {
    assertThat(response.statusCode).isEqualTo(status)
    assertThat(response.headers.contentType).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON)
    assertThat(response.body?.path("status")?.asInt()).isEqualTo(status.value())
    assertThat(response.body?.path("type")?.asText()).isEqualTo("urn:finops:problem:$code")
    assertThat(response.body?.path("detail")?.asText()).isNotBlank()
  }

  private fun request(
    method: HttpMethod,
    path: String,
    token: String?,
    body: String? = null,
    keys: List<String> = listOf(UUID.randomUUID().toString()),
  ): ResponseEntity<JsonNode> {
    val headers = HttpHeaders().apply {
      if (token != null) setBearerAuth(token)
      if (body != null) contentType = MediaType.APPLICATION_JSON
      if (method == HttpMethod.POST && (path == "/api/v1/transfers" || path.endsWith("/reversals"))) {
        keys.forEach { add("Idempotency-Key", it) }
      }
    }
    return http.exchange(path, method, HttpEntity(body, headers), JsonNode::class.java)
  }

  private fun token(
    subject: String,
    scope: String = "accounts:customer",
    audience: String = "finops",
    secondsToExpiry: Long = 120,
  ): String {
    val now = Instant.now()
    val claims = JwtClaimsSet.builder()
      .issuer("urn:finops:local")
      .subject(subject)
      .audience(listOf(audience))
      .issuedAt(now.minusSeconds(180))
      .expiresAt(now.plusSeconds(secondsToExpiry))
      .claim("scope", scope)
      .build()
    val header = JwsHeader.with(MacAlgorithm.HS256).build()
    return encoder.encode(JwtEncoderParameters.from(header, claims)).tokenValue
  }
}
