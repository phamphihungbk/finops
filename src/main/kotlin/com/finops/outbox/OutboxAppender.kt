package com.finops.outbox

import com.finopsdb.jooq.Tables.OUTBOX_EVENT
import java.time.ZoneOffset
import org.jooq.DSLContext
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

@Service
class OutboxAppender internal constructor(private val db: DSLContext) {
  @Transactional(propagation = Propagation.MANDATORY)
  fun append(event: OutboxEvent) {
    db.insertInto(OUTBOX_EVENT)
      .set(OUTBOX_EVENT.EVENT_ID, event.eventId)
      .set(OUTBOX_EVENT.EVENT_TYPE, event.eventType)
      .set(OUTBOX_EVENT.SCHEMA_VERSION, event.schemaVersion)
      .set(OUTBOX_EVENT.TRANSFER_ID, event.transferId)
      .set(OUTBOX_EVENT.OCCURRED_AT, event.occurredAt.atOffset(ZoneOffset.UTC))
      .execute()
  }
}
