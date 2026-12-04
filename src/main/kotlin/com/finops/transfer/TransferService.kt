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
import com.finops.outbox.OutboxAppender
import com.finops.outbox.OutboxEvent
import com.finops.risk.RISK_EXPIRED_SQL_STATE
import com.finops.risk.RiskAdmission
import com.finops.risk.RiskKind
import com.finops.risk.RiskRequest
import com.finops.risk.RiskTransfer
import com.finops.risk.requireOutsideRiskTransaction
import com.finops.risk.riskRejection
import com.finops.transfer.TransferResult.Rejection
import com.finops.transfer.internal.PostgresTransferRepository
import com.finops.transfer.internal.TransferCollision
import com.finops.transfer.internal.TransferTransaction
import com.finops.transfer.internal.fingerprint
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.core.NestedRuntimeException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager

@Service
class TransferService internal constructor(
  private val accounts: AccountEligibility,
  private val ledger: LedgerTransfers,
  private val transfers: PostgresTransferRepository,
  manager: PlatformTransactionManager,
  private val outbox: OutboxAppender,
  private val risk: RiskAdmission,
) {
  private val transaction = TransferTransaction(manager, name = "internal-transfer")

  // This operation owns the outermost transaction so translated failures are already rolled back.
  fun execute(actor: CustomerId, command: TransferCommand, key: UUID): TransferResult {
    requireOutsideRiskTransaction()
    val invalid = when {
      !command.amount.isPositive -> Rejection.INVALID_AMOUNT
      command.source == command.destination -> Rejection.SAME_ACCOUNT
      else -> null
    }
    return invalid ?: try {
      admit(actor, command, key)
    } catch (rejection: LedgerTransferRejected) {
      when (rejection.reason) {
        LedgerTransferRejection.INSUFFICIENT_FUNDS -> Rejection.INSUFFICIENT_FUNDS
        LedgerTransferRejection.BALANCE_LIMIT -> Rejection.BALANCE_LIMIT
      }
    } catch (failure: NestedRuntimeException) {
      rejectedByRisk(failure)
    } catch (failure: org.jooq.exception.DataAccessException) {
      rejectedByRisk(failure)
    }
  }

  private fun rejectedByRisk(failure: RuntimeException) =
    failure.riskRejection()?.let { Rejection.valueOf(it.name) } ?: throw failure

  private fun admit(actor: CustomerId, command: TransferCommand, key: UUID): TransferResult {
    if (!risk.enabled()) return transaction.execute { executeLocked(actor, command, key) }
    return if (accounts.ownedCurrency(command.source, actor) == null) {
      Rejection.SOURCE_NOT_FOUND
    } else {
      transfers.findCollision(actor, command.reference, key)?.resolve(actor, command)
        ?: executeWithApproval(actor, command, key)
    }
  }

  private fun executeWithApproval(actor: CustomerId, command: TransferCommand, key: UUID): TransferResult {
    val terms = RiskTransfer(command.source.value, command.destination.value, command.reference, key)
    val request = RiskRequest.transfer(actor.value, command.amount, terms)
    var envelope = risk.decide(request)
    return transaction.execute(RISK_EXPIRED_SQL_STATE, { expired ->
      envelope = risk.refreshIfNeeded(request, envelope, expired)
    }) { executeLocked(actor, command, key) { risk.authorize(RiskKind.TRANSFER, it, envelope) } }
  }

  private fun executeLocked(
    actor: CustomerId,
    command: TransferCommand,
    key: UUID,
    authorize: (UUID) -> Unit = {},
  ): TransferResult {
    val locked = accounts.lockTransferAccounts(command.source, command.destination)
    val source = locked[command.source]?.takeIf { it.owner == actor } ?: return Rejection.SOURCE_NOT_FOUND
    val existing = transfers.findCollision(actor, command.reference, key)
    return existing?.resolve(actor, command)
      ?: eligibilityRejection(command, source, locked[command.destination])
      ?: post(actor, command, key, authorize)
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

  private fun post(actor: CustomerId, command: TransferCommand, key: UUID, authorize: (UUID) -> Unit): TransferResult {
    val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
    val transfer = Transfer(TransferId(UUID.randomUUID()), command, actor, JournalEntryId(UUID.randomUUID()), now, now)
    val event = OutboxEvent(UUID.randomUUID(), "TransferCompleted", 1, transfer.id.value, transfer.completedAt)
    val response = transfers.claim(transfer, key, event.eventId)
    if (response == null) {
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
    authorize(transfer.id.value)
    outbox.append(event)
    return TransferResult.Completed(transfer, response, replayed = false)
  }

  private fun TransferCollision.resolve(actor: CustomerId, command: TransferCommand): TransferResult = when {
    replay == null -> Rejection.CONFLICTING_REFERENCE
    accounts.ownedCurrency(transfer.command.source, actor) == null -> Rejection.SOURCE_NOT_FOUND
    command.fingerprint(replay.version) != replay.fingerprint -> Rejection.IDEMPOTENCY_KEY_MISMATCH
    else -> TransferResult.Completed(transfer, replay.response, replayed = true)
  }
}
