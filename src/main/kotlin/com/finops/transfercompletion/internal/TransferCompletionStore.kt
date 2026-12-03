package com.finops.transfercompletion.internal

import com.finops.eventdelivery.TransferCompletedV1
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

internal class TransferCompletionStore(dataSource: DataSource) {
  private val jdbc = JdbcTemplate(dataSource)
  private val transaction = TransactionTemplate(JdbcTransactionManager(dataSource)).apply {
    setName("transfer-completion-consumer")
    isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
  }

  fun process(event: TransferCompletedV1) {
    transaction.executeWithoutResult { status ->
      check(status.isNewTransaction) { "Completion processing must own its transaction" }
      val inserted = jdbc.update(
        """
        insert into finops_delivery.consumer_receipt (consumer_name, event_id)
        values (?, ?) on conflict do nothing
        """.trimIndent(),
        CONSUMER_NAME,
        event.eventId,
      )
      if (inserted == 1) insertProjection(event) else checkDuplicate(event)
    }
  }

  private fun insertProjection(event: TransferCompletedV1) {
    jdbc.update(
      "insert into finops_delivery.transfer_completion (transfer_id, event_id, occurred_at) values (?, ?, ?)",
      event.transferId,
      event.eventId,
      event.occurredAt.atOffset(ZoneOffset.UTC),
    )
  }

  private fun checkDuplicate(event: TransferCompletedV1) {
    val existing = jdbc.queryForObject(
      "select transfer_id, occurred_at from finops_delivery.transfer_completion where event_id = ?",
      { rs, _ ->
        TransferCompletedV1(
          event.eventId,
          rs.getObject("transfer_id", UUID::class.java),
          rs.getObject("occurred_at", OffsetDateTime::class.java).toInstant(),
        )
      },
      event.eventId,
    )
    check(existing == event) { "Conflicting completion event identity" }
  }

  private companion object {
    const val CONSUMER_NAME = "transfer-completion"
  }
}
