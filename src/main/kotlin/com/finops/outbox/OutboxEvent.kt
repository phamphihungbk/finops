package com.finops.outbox

import java.time.Instant
import java.util.UUID

data class OutboxEvent(
  val eventId: UUID,
  val eventType: String,
  val schemaVersion: Short,
  val transferId: UUID,
  val occurredAt: Instant,
)
