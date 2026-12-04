package com.finops.notification.internal

import com.finops.eventdelivery.CompletionConflict
import com.finops.eventdelivery.TransferCompletedV1
import java.sql.SQLException
import java.time.ZoneOffset
import javax.sql.DataSource
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

internal class NotificationStore(source: DataSource) {
  private val jdbc = JdbcTemplate(source)
  private val transaction = TransactionTemplate(JdbcTransactionManager(source)).apply {
    setName("notification-consumer")
    isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
  }

  fun process(event: TransferCompletedV1) {
    try {
      transaction.executeWithoutResult { status ->
        check(status.isNewTransaction) { "Notification processing must own its transaction" }
        jdbc.queryForObject(
          "select finops_notifications.apply_notification(?, ?, ?)",
          String::class.java,
          event.eventId,
          event.transferId,
          event.occurredAt.atOffset(ZoneOffset.UTC),
        )
      }
    } catch (failure: DataAccessException) {
      val state = generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLException>().firstOrNull()
      throw when (state?.sqlState) {
        "F4301" -> CompletionConflict("EVENT_ID_CONFLICT")
        "F4302" -> CompletionConflict("TRANSFER_ID_CONFLICT")
        else -> failure
      }
    }
  }
}
