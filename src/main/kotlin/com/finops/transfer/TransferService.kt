package com.finops.transfer

import com.fasterxml.jackson.databind.ObjectMapper
import com.finops.account.AccountEligibility
import com.finops.account.AccountOwnership
import com.finops.account.CustomerId
import com.finops.account.LockedTransferAccount
import com.finops.ledger.JournalDetails
import com.finops.ledger.JournalEntryId
import com.finops.ledger.JournalSource
import com.finops.ledger.LedgerTransferRejected
import com.finops.ledger.LedgerTransferRejection
import com.finops.ledger.LedgerTransfers
import com.finops.transfer.TransferResult.Rejection
import com.finops.transfer.internal.FINGERPRINT_VERSION
import com.finops.transfer.internal.PostgresTransferRepository
import com.finops.transfer.internal.TransferCollision
import com.finops.transfer.internal.TransferReplay
import com.finops.transfer.internal.TransferTransaction
import com.finops.transfer.internal.fingerprint
import com.finops.transfer.internal.snapshot
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

@Service
class TransferService internal constructor(
  private val accounts: AccountEligibility,
  private val ledger: LedgerTransfers,
  private val transfers: PostgresTransferRepository,
  manager: PlatformTransactionManager,
  private val ownership: AccountOwnership,
  private val json: ObjectMapper,
) {
  private val transaction = TransferTransaction(manager)

  // This operation owns the outermost transaction so translated failures are already rolled back.
  @Transactional(propagation = Propagation.NEVER)
  fun execute(actor: CustomerId, command: TransferCommand, key: UUID): TransferResult {
    val invalid = when {
      !command.amount.isPositive -> Rejection.INVALID_AMOUNT
      command.source == command.destination -> Rejection.SAME_ACCOUNT
      else -> null
    }
    return invalid ?: try {
      transaction.execute { executeLocked(actor, command, key) }
    } catch (rejection: LedgerTransferRejected) {
      when (rejection.reason) {
        LedgerTransferRejection.INSUFFICIENT_FUNDS -> Rejection.INSUFFICIENT_FUNDS
        LedgerTransferRejection.BALANCE_LIMIT -> Rejection.BALANCE_LIMIT
      }
    }
  }

  private fun executeLocked(actor: CustomerId, command: TransferCommand, key: UUID): TransferResult {
    val locked = accounts.lockTransferAccounts(command.source, command.destination)
    val source = locked[command.source]?.takeIf { it.owner == actor } ?: return Rejection.SOURCE_NOT_FOUND
    val existing = transfers.findCollision(actor, command.reference, key)
    return existing?.resolve(actor, command)
      ?: eligibilityRejection(command, source, locked[command.destination])
      ?: post(actor, command, key)
  }

  private fun eligibilityRejection(
    command: TransferCommand,
    source: LockedTransferAccount,
    destination: LockedTransferAccount?,
  ): Rejection? = when {
    !source.active -> Rejection.SOURCE_INELIGIBLE
    destination?.active != true -> Rejection.DESTINATION_UNAVAILABLE
    command.amount.currency != source.currency || command.amount.currency != destination.currency ->
      Rejection.CURRENCY_MISMATCH
    else -> null
  }

  private fun post(actor: CustomerId, command: TransferCommand, key: UUID): TransferResult {
    val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
    val transfer = Transfer(TransferId(UUID.randomUUID()), command, actor, JournalEntryId(UUID.randomUUID()), now, now)
    val response = transfer.snapshot(json)
    val replay = TransferReplay(key, FINGERPRINT_VERSION, command.fingerprint(FINGERPRINT_VERSION), response)
    if (!transfers.claim(transfer, replay)) {
      val existing = checkNotNull(transfers.findCollision(actor, command.reference, key)) {
        "Transfer insert failed without a reference or key collision"
      }
      return existing.resolve(actor, command)
    }
    ledger.post(
      command.source,
      command.destination,
      command.amount,
      JournalDetails(
        transfer.journalId,
        JournalSource.INTERNAL_TRANSFER,
        transfer.id.value,
        command.amount.currency,
        now,
        now,
      ),
    )
    return TransferResult.Completed(transfer, response, replayed = false)
  }

  private fun TransferCollision.resolve(actor: CustomerId, command: TransferCommand): TransferResult = when {
    replay == null -> Rejection.CONFLICTING_REFERENCE
    ownership.ownedCurrency(transfer.command.source, actor) == null -> Rejection.SOURCE_NOT_FOUND
    command.fingerprint(replay.version) != replay.fingerprint -> Rejection.IDEMPOTENCY_KEY_MISMATCH
    else -> TransferResult.Completed(transfer, replay.response, replayed = true)
  }
}
