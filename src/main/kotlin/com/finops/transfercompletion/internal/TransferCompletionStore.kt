package com.finops.transfercompletion.internal

import com.finops.eventdelivery.TransferCompletedV1
import java.sql.SQLException
import java.time.ZoneOffset
import javax.sql.DataSource
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

internal class CompletionConflict(val failureCode: String) :
  IllegalStateException("Conflicting completion event identity")

internal const val COMPLETION_CONSUMER_NAME = "transfer-completion"

internal class TransferCompletionStore(dataSource: DataSource) {
  private val jdbc = JdbcTemplate(dataSource)
  private val transaction = TransactionTemplate(JdbcTransactionManager(dataSource)).apply {
    setName("transfer-completion-consumer")
    isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
  }

  fun process(event: TransferCompletedV1) {
    try {
      transaction.executeWithoutResult { status ->
        check(status.isNewTransaction) { "Completion processing must own its transaction" }
        jdbc.queryForObject(
          "select finops_delivery.apply_completion(?, ?, ?)",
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
