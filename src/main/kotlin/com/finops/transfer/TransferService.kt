package com.finops.transfer

import com.finops.account.AccountEligibility
import com.finops.account.CustomerId
import com.finops.account.LockedTransferAccount
import com.finops.ledger.JournalDetails
import com.finops.ledger.JournalEntryId
import com.finops.ledger.JournalSource
import com.finops.ledger.LedgerTransferRejected
import com.finops.ledger.LedgerTransferRejection
import com.finops.ledger.LedgerTransfers
import com.finops.transfer.TransferResult.Rejection
import com.finops.transfer.internal.PostgresTransferRepository
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate

@Service
class TransferService internal constructor(
  private val accounts: AccountEligibility,
  private val ledger: LedgerTransfers,
  private val transfers: PostgresTransferRepository,
  manager: PlatformTransactionManager,
) {
  private val transaction = TransactionTemplate(manager).apply {
    isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
  }

  // This operation owns the outermost transaction so translated failures are already rolled back.
  @Transactional(propagation = Propagation.NEVER)
  fun execute(actor: CustomerId, command: TransferCommand): TransferResult {
    val invalid = when {
      !command.amount.isPositive -> Rejection.INVALID_AMOUNT
      command.source == command.destination -> Rejection.SAME_ACCOUNT
      else -> null
    }
    return invalid ?: try {
      checkNotNull(transaction.execute { executeLocked(actor, command) })
    } catch (rejection: LedgerTransferRejected) {
      when (rejection.reason) {
        LedgerTransferRejection.INSUFFICIENT_FUNDS -> Rejection.INSUFFICIENT_FUNDS
        LedgerTransferRejection.BALANCE_LIMIT -> Rejection.BALANCE_LIMIT
      }
    }
  }

  private fun executeLocked(actor: CustomerId, command: TransferCommand): TransferResult {
    val locked = accounts.lockTransferAccounts(command.source, command.destination)
    val source = locked[command.source]?.takeIf { it.owner == actor } ?: return Rejection.SOURCE_NOT_FOUND
    val existing = transfers.findByReference(actor, command.reference)
    return existing?.collision(command)
      ?: eligibilityRejection(command, source, locked[command.destination])
      ?: post(actor, command)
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

  private fun post(actor: CustomerId, command: TransferCommand): TransferResult {
    val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
    val transfer = Transfer(TransferId(UUID.randomUUID()), command, actor, JournalEntryId(UUID.randomUUID()), now, now)
    if (!transfers.claim(transfer)) {
      return checkNotNull(transfers.findByReference(actor, command.reference)).collision(command)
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
    return TransferResult.Completed(transfer)
  }

  private fun Transfer.collision(request: TransferCommand): Rejection =
    if (command == request) Rejection.DUPLICATE_REFERENCE else Rejection.CONFLICTING_REFERENCE
}
