package com.finops.transfercompletion

import com.finops.eventdelivery.EventReplay
import com.finops.eventdelivery.TransferEventConsumer
import java.sql.Connection

typealias ReplayResult = com.finops.eventdelivery.ReplayResult

/** The caller closes the dedicated replay connection. */
class CompletionReplay(connection: Connection) {
  private val replay = EventReplay(connection, TransferEventConsumer.COMPLETION)

  fun replay(quarantineId: Long, reason: String): ReplayResult = replay.replay(quarantineId, reason)
}
