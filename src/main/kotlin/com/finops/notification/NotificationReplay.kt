package com.finops.notification

import com.finops.eventdelivery.EventReplay
import com.finops.eventdelivery.ReplayResult
import com.finops.eventdelivery.TransferEventConsumer
import java.sql.Connection

/** The CLI supplies and closes the dedicated replay connection. */
class NotificationReplay(connection: Connection) {
  private val replay = EventReplay(connection, TransferEventConsumer.NOTIFICATIONS)

  fun replay(quarantineId: Long, reason: String): ReplayResult = replay.replay(quarantineId, reason)
}
