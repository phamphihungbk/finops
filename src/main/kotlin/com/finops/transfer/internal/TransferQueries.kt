package com.finops.transfer.internal

import com.fasterxml.jackson.annotation.JsonInclude
import com.finops.account.AccountId
import com.finops.account.AccountOwnership
import com.finops.account.CustomerId
import com.finops.transfer.Transfer
import com.finops.transfer.TransferId
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

internal enum class TransferDirection { INCOMING, OUTGOING, BETWEEN_OWN_ACCOUNTS }

internal data class TransferResponse(
  val id: UUID,
  val sourceAccountId: UUID?,
  val destinationAccountId: UUID?,
  val amount: String,
  val currency: String,
  val status: String,
  val createdAt: Instant,
  val completedAt: Instant,
  val reference: UUID?,
  val direction: TransferDirection?,
  @get:JsonInclude(JsonInclude.Include.NON_NULL)
  val reversedAt: Instant? = null,
)

internal data class TransferPage(
  val items: List<TransferResponse>,
  val limit: Int,
  val offset: Int,
  val hasMore: Boolean,
)

internal fun Transfer.response(
  source: AccountId?,
  destination: AccountId?,
  reference: UUID?,
  direction: TransferDirection? = null,
) = TransferResponse(
  id.value,
  source?.value,
  destination?.value,
  command.amount.decimalAmount(),
  command.amount.currency.code,
  status.name,
  createdAt,
  completedAt,
  reference,
  direction,
)

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
internal class TransferQueries(
  private val transfers: PostgresTransferRepository,
  private val accounts: AccountOwnership,
  private val reversals: PostgresReversalRepository,
) {
  fun detail(id: TransferId, viewer: CustomerId): TransferResponse? = transfers.find(id)?.visibleTo(viewer)
    ?.copy(reversedAt = reversals.timestamps(listOf(id))[id.value])

  fun history(account: AccountId, viewer: CustomerId, limit: Int, offset: Int): TransferPage? {
    if (accounts.ownedCurrency(account, viewer) == null) return null
    val rows = transfers.history(account, limit + 1, offset)
    val page = rows.take(limit)
    val reversed = reversals.timestamps(page.map { it.id })
    val items = page.map { checkNotNull(it.visibleTo(viewer, account)).copy(reversedAt = reversed[it.id.value]) }
    return TransferPage(items, limit, offset, rows.size > limit)
  }

  private fun Transfer.visibleTo(viewer: CustomerId, anchor: AccountId? = null): TransferResponse? {
    val source = command.source.takeIf { it == anchor || accounts.ownedCurrency(it, viewer) != null }
    val destination = command.destination.takeIf { it == anchor || accounts.ownedCurrency(it, viewer) != null }
    val direction = when {
      anchor == command.source -> TransferDirection.OUTGOING
      anchor == command.destination -> TransferDirection.INCOMING
      source != null && destination != null -> TransferDirection.BETWEEN_OWN_ACCOUNTS
      source != null -> TransferDirection.OUTGOING
      destination != null -> TransferDirection.INCOMING
      else -> return null
    }
    return response(source, destination, command.reference.takeIf { initiatedBy == viewer }, direction)
  }
}
