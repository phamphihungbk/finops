package com.finops.transfer.internal

import com.finops.account.AccountEligibility
import com.finops.ledger.JournalDetails
import com.finops.ledger.JournalEntryId
import com.finops.ledger.JournalSource
import com.finops.ledger.LedgerTransferRejected
import com.finops.ledger.LedgerTransferRejection
import com.finops.ledger.LedgerTransfers
import com.finops.transfer.Transfer
import com.finops.transfer.TransferId
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import java.util.UUID
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

private const val REVERSAL_FINGERPRINT_VERSION: Short = 1
private const val REVERSAL_WINDOW_DAYS = 7L
private val reversalWindow = Duration.ofDays(REVERSAL_WINDOW_DAYS)

internal data class ReversalAdmin(val issuer: String, val subject: String)

internal sealed interface ReversalResult {
  data class Completed(val response: ReversalResponse, val replayed: Boolean) : ReversalResult

  enum class Rejected : ReversalResult {
    TRANSFER_NOT_FOUND,
    ACCOUNT_INELIGIBLE,
    REVERSAL_EXPIRED,
    INSUFFICIENT_FUNDS,
    BALANCE_LIMIT,
    ALREADY_REVERSED,
    IDEMPOTENCY_KEY_MISMATCH,
  }
}

@Configuration(proxyBeanMethods = false)
internal class ReversalClockConfiguration {
  @Bean
  fun reversalClock(): Clock = Clock.systemUTC()
}

@Service
internal class TransferReversalService(
  private val accounts: AccountEligibility,
  private val ledger: LedgerTransfers,
  private val transfers: PostgresTransferRepository,
  private val reversals: PostgresReversalRepository,
  private val reversalClock: Clock,
  manager: PlatformTransactionManager,
) {
  private val transaction = TransferTransaction(manager, name = "transfer-reversal")

  @Transactional(propagation = Propagation.NEVER)
  fun execute(admin: ReversalAdmin, original: TransferId, key: UUID, reason: String): ReversalResult = try {
    transaction.execute { executeAttempt(admin, original, key, reason) }
  } catch (rejection: LedgerTransferRejected) {
    when (rejection.reason) {
      LedgerTransferRejection.INSUFFICIENT_FUNDS -> ReversalResult.Rejected.INSUFFICIENT_FUNDS
      LedgerTransferRejection.BALANCE_LIMIT -> ReversalResult.Rejected.BALANCE_LIMIT
    }
  }

  private fun executeAttempt(admin: ReversalAdmin, original: TransferId, key: UUID, reason: String): ReversalResult =
    resolveCollision(admin, original, key, reason)
      ?: transfers.find(original)?.let { executeLocked(admin, it, key, reason) }
      ?: ReversalResult.Rejected.TRANSFER_NOT_FOUND

  private fun executeLocked(admin: ReversalAdmin, transfer: Transfer, key: UUID, reason: String): ReversalResult {
    val locked = accounts.lockTransferAccounts(transfer.command.source, transfer.command.destination)
    resolveCollision(admin, transfer.id, key, reason)?.let { return it }
    check(locked.size == 2) { "A transfer participant is missing" }
    val now = reversalClock.instant().truncatedTo(ChronoUnit.MICROS)
    return when {
      locked.values.any { !it.active } -> ReversalResult.Rejected.ACCOUNT_INELIGIBLE
      now >= transfer.completedAt.plus(reversalWindow) -> ReversalResult.Rejected.REVERSAL_EXPIRED
      else -> post(admin, transfer, key, reason, now)
    }
  }

  private fun post(admin: ReversalAdmin, transfer: Transfer, key: UUID, reason: String, now: Instant): ReversalResult {
    val response = ReversalResponse(UUID.randomUUID(), transfer.id.value, now)
    val binding = ReversalBinding(
      key,
      REVERSAL_FINGERPRINT_VERSION,
      fingerprint(transfer.id, reason, REVERSAL_FINGERPRINT_VERSION),
      response,
    )
    val journal = JournalEntryId(UUID.randomUUID())
    if (!reversals.claim(admin, reason, journal, binding)) {
      return checkNotNull(resolveCollision(admin, transfer.id, key, reason)) { "Reversal claim has no collision" }
    }
    ledger.reverse(
      transfer.journalId,
      JournalDetails(journal, JournalSource.TRANSFER_REVERSAL, response.id, transfer.command.amount.currency, now, now),
    )
    return ReversalResult.Completed(response, replayed = false)
  }

  private fun resolveCollision(admin: ReversalAdmin, original: TransferId, key: UUID, reason: String): ReversalResult? {
    val existing = reversals.collision(admin, original, key) ?: return null
    val binding = existing.binding
    return when {
      binding == null -> ReversalResult.Rejected.ALREADY_REVERSED
      binding.fingerprint != fingerprint(original, reason, binding.version) ->
        ReversalResult.Rejected.IDEMPOTENCY_KEY_MISMATCH
      else -> ReversalResult.Completed(binding.response, replayed = true)
    }
  }

  private fun fingerprint(original: TransferId, reason: String, version: Short): String {
    check(version == REVERSAL_FINGERPRINT_VERSION) { "Unsupported reversal fingerprint version" }
    val id = ByteBuffer.allocate(2 * Long.SIZE_BYTES)
      .putLong(original.value.mostSignificantBits).putLong(original.value.leastSignificantBits)
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(id.array())
    return HexFormat.of().formatHex(digest.digest(reason.toByteArray(Charsets.UTF_8)))
  }
}
