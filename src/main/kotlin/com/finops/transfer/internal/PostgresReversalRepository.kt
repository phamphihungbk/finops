package com.finops.transfer.internal

import com.finops.ledger.JournalEntryId
import com.finops.transfer.TransferId
import com.finopsdb.jooq.Tables.TRANSFER_REVERSAL
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Repository

internal data class ReversalResponse(val id: UUID, val originalTransferId: UUID, val reversedAt: Instant)

internal data class ReversalBinding(
  val key: UUID,
  val version: Short,
  val fingerprint: String,
  val response: ReversalResponse,
)

internal data class ReversalCollision(val binding: ReversalBinding?)

@Repository
internal class PostgresReversalRepository(private val db: DSLContext) {
  fun claim(actor: ReversalAdmin, reason: String, journal: JournalEntryId, binding: ReversalBinding): Boolean =
    db.insertInto(TRANSFER_REVERSAL)
      .set(TRANSFER_REVERSAL.ID, binding.response.id)
      .set(TRANSFER_REVERSAL.ORIGINAL_TRANSFER_ID, binding.response.originalTransferId)
      .set(TRANSFER_REVERSAL.JOURNAL_ENTRY_ID, journal.value)
      .set(TRANSFER_REVERSAL.REVERSED_AT, binding.response.reversedAt.atOffset(ZoneOffset.UTC))
      .set(TRANSFER_REVERSAL.ADMIN_ISSUER, actor.issuer)
      .set(TRANSFER_REVERSAL.ADMIN_SUBJECT, actor.subject)
      .set(TRANSFER_REVERSAL.REASON, reason)
      .set(TRANSFER_REVERSAL.IDEMPOTENCY_KEY, binding.key)
      .set(TRANSFER_REVERSAL.FINGERPRINT_VERSION, binding.version)
      .set(TRANSFER_REVERSAL.REQUEST_FINGERPRINT, binding.fingerprint)
      .onConflictDoNothing()
      .execute() == 1

  fun collision(actor: ReversalAdmin, original: TransferId, key: UUID): ReversalCollision? {
    val ownsKey = TRANSFER_REVERSAL.ADMIN_ISSUER.eq(actor.issuer)
      .and(TRANSFER_REVERSAL.ADMIN_SUBJECT.eq(actor.subject))
      .and(TRANSFER_REVERSAL.IDEMPOTENCY_KEY.eq(key))
    val match = DSL.field(ownsKey)
    return db.select(TRANSFER_REVERSAL.asterisk(), match)
      .from(TRANSFER_REVERSAL)
      .where(ownsKey.or(TRANSFER_REVERSAL.ORIGINAL_TRANSFER_ID.eq(original.value)))
      .orderBy(match.desc())
      .limit(1)
      .fetchOne()?.let { result ->
        if (result[match] != true) return ReversalCollision(null)
        val row = result.into(TRANSFER_REVERSAL)
        ReversalCollision(
          ReversalBinding(
            checkNotNull(row.idempotencyKey),
            checkNotNull(row.fingerprintVersion),
            checkNotNull(row.requestFingerprint),
            ReversalResponse(
              checkNotNull(row.id),
              checkNotNull(row.originalTransferId),
              checkNotNull(row.reversedAt).toInstant(),
            ),
          ),
        )
      }
  }

  fun timestamps(ids: List<TransferId>): Map<UUID, Instant> = if (ids.isEmpty()) {
    emptyMap()
  } else {
    db.select(TRANSFER_REVERSAL.ORIGINAL_TRANSFER_ID, TRANSFER_REVERSAL.REVERSED_AT)
      .from(TRANSFER_REVERSAL)
      .where(TRANSFER_REVERSAL.ORIGINAL_TRANSFER_ID.`in`(ids.map { it.value }))
      .fetch()
      .associate { checkNotNull(it.value1()) to checkNotNull(it.value2()).toInstant() }
  }
}
