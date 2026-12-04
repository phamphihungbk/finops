package com.finops.transfer

import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.ledger.JournalEntryId
import com.finops.shared.Money
import java.time.Instant
import java.util.UUID

@JvmInline
value class TransferId(val value: UUID)

data class TransferCommand(val source: AccountId, val destination: AccountId, val amount: Money, val reference: UUID)

enum class TransferStatus { COMPLETED }

class Transfer internal constructor(
  val id: TransferId,
  val command: TransferCommand,
  val initiatedBy: CustomerId,
  val journalId: JournalEntryId,
  val createdAt: Instant,
  val completedAt: Instant,
) {
  init {
    require(command.source != command.destination && command.amount.isPositive)
    require(completedAt >= createdAt)
  }

  val status: TransferStatus get() = TransferStatus.COMPLETED
}

data class TransferCreationResponse(val status: Int, val location: String, val body: String)

sealed interface TransferResult {
  data class Completed(val transfer: Transfer, val response: TransferCreationResponse, val replayed: Boolean) :
    TransferResult

  enum class Rejection : TransferResult {
    INVALID_AMOUNT,
    SAME_ACCOUNT,
    SOURCE_NOT_FOUND,
    SOURCE_INELIGIBLE,
    DESTINATION_UNAVAILABLE,
    CURRENCY_MISMATCH,
    INSUFFICIENT_FUNDS,
    BALANCE_LIMIT,
    IDEMPOTENCY_KEY_MISMATCH,
    CONFLICTING_REFERENCE,
    LIMIT_EXCEEDED,
    RISK_DENIED,
    RISK_UNAVAILABLE,
  }
}
