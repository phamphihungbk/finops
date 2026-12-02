package com.finops.transfer.internal

import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.ledger.JournalEntryId
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.Transfer
import com.finops.transfer.TransferCommand
import com.finops.transfer.TransferCreationResponse
import com.finops.transfer.TransferId
import com.finopsdb.jooq.Tables.TRANSFER
import com.finopsdb.jooq.tables.records.TransferRecord
import java.time.ZoneOffset
import java.util.UUID
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.springframework.stereotype.Repository

@Repository
internal class PostgresTransferRepository(private val db: DSLContext) {
  fun claim(transfer: Transfer, replay: TransferReplay): Boolean = db.insertInto(TRANSFER)
    .set(TRANSFER.ID, transfer.id.value)
    .set(TRANSFER.SOURCE_ACCOUNT_ID, transfer.command.source.value)
    .set(TRANSFER.DESTINATION_ACCOUNT_ID, transfer.command.destination.value)
    .set(TRANSFER.AMOUNT_MINOR, transfer.command.amount.minorUnits)
    .set(TRANSFER.CURRENCY, transfer.command.amount.currency.code)
    .set(TRANSFER.INITIATED_BY, transfer.initiatedBy.value)
    .set(TRANSFER.BUSINESS_REFERENCE, transfer.command.reference)
    .set(TRANSFER.STATUS, transfer.status.name)
    .set(TRANSFER.CREATED_AT, transfer.createdAt.atOffset(ZoneOffset.UTC))
    .set(TRANSFER.COMPLETED_AT, transfer.completedAt.atOffset(ZoneOffset.UTC))
    .set(TRANSFER.JOURNAL_ENTRY_ID, transfer.journalId.value)
    .set(TRANSFER.IDEMPOTENCY_KEY, replay.key)
    .set(TRANSFER.FINGERPRINT_VERSION, replay.version)
    .set(TRANSFER.REQUEST_FINGERPRINT, replay.fingerprint)
    .set(TRANSFER.REPLAY_HTTP_STATUS, replay.response.status.toShort())
    .set(TRANSFER.REPLAY_LOCATION, replay.response.location)
    .set(TRANSFER.REPLAY_BODY, JSONB.valueOf(replay.response.body))
    .onConflictDoNothing()
    .execute() == 1

  fun findCollision(customer: CustomerId, reference: UUID, key: UUID): TransferCollision? = db.selectFrom(TRANSFER)
    .where(TRANSFER.INITIATED_BY.eq(customer.value))
    .and(TRANSFER.IDEMPOTENCY_KEY.eq(key).or(TRANSFER.BUSINESS_REFERENCE.eq(reference)))
    .orderBy(DSL.`when`(TRANSFER.IDEMPOTENCY_KEY.eq(key), 0).otherwise(1))
    .limit(1)
    .fetchOne()?.let { record ->
      TransferCollision(record.toDomain(), record.toReplay(key))
    }

  private fun TransferRecord.toReplay(key: UUID): TransferReplay? = idempotencyKey?.takeIf { it == key }?.let {
    TransferReplay(
      it,
      checkNotNull(fingerprintVersion),
      checkNotNull(requestFingerprint),
      TransferCreationResponse(
        checkNotNull(replayHttpStatus).toInt(),
        checkNotNull(replayLocation),
        checkNotNull(replayBody).data(),
      ),
    )
  }

  fun find(id: TransferId): Transfer? = db.selectFrom(TRANSFER).where(TRANSFER.ID.eq(id.value)).fetchOne()?.toDomain()

  fun history(accountId: AccountId, limit: Int, offset: Int): List<Transfer> = db.selectFrom(TRANSFER)
    .where(TRANSFER.SOURCE_ACCOUNT_ID.eq(accountId.value).or(TRANSFER.DESTINATION_ACCOUNT_ID.eq(accountId.value)))
    .orderBy(TRANSFER.COMPLETED_AT.desc(), TRANSFER.ID.desc())
    .limit(limit)
    .offset(offset)
    .fetch { it.toDomain() }

  private fun TransferRecord.toDomain(): Transfer = Transfer(
    TransferId(checkNotNull(id)),
    TransferCommand(
      AccountId(checkNotNull(sourceAccountId)),
      AccountId(checkNotNull(destinationAccountId)),
      Money.ofMinorUnits(checkNotNull(amountMinor), Currency.fromCode(checkNotNull(currency))),
      checkNotNull(businessReference),
    ),
    CustomerId(checkNotNull(initiatedBy)),
    JournalEntryId(checkNotNull(journalEntryId)),
    checkNotNull(createdAt).toInstant(),
    checkNotNull(completedAt).toInstant(),
  )
}
