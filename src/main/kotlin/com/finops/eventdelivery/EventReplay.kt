package com.finops.eventdelivery

import java.sql.Connection
import java.sql.SQLException
import java.time.ZoneOffset
import java.util.UUID
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

/** Owns neither connection creation nor credentials. The caller must close the dedicated connection. */
internal class EventReplay(connection: Connection, private val consumer: TransferEventConsumer) {
  private val jdbc = JdbcTemplate(SingleConnectionDataSource(connection, true))

  fun replay(quarantineId: Long, reason: String): ReplayResult {
    val admission = checkNotNull(
      jdbc.queryForObject(
        "select * from ${consumer.schema}.begin_replay(?, ?)",
        { row, _ -> ReplayResult(row.getObject("attempt", UUID::class.java), row.getString("result")) },
        quarantineId,
        reason,
      ),
    )
    if (admission.outcome != "STARTED") return admission
    val attempt = checkNotNull(admission.attempt)
    return ReplayResult(attempt, applyOriginal(attempt))
  }

  private fun applyOriginal(attempt: UUID): String = try {
    val original = checkNotNull(
      jdbc.queryForObject(
        "select * from ${consumer.schema}.replay_record(?)",
        { row, _ -> row.getBytes("original_key") to row.getBytes("original_value") },
        attempt,
      ),
    )
    val event = decodeCompletion(original.first, original.second)
    checkNotNull(
      jdbc.queryForObject(
        "select ${consumer.schema}.commit_replay(?, ?, ?, ?)",
        String::class.java,
        attempt,
        event.eventId,
        event.transferId,
        event.occurredAt.atOffset(ZoneOffset.UTC),
      ),
    )
  } catch (_: InvalidCompletionRecord) {
    recordFailure(attempt)
  } catch (failure: DataAccessException) {
    val sql = generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLException>().firstOrNull()
    if (sql?.sqlState == null || sql.sqlState.startsWith("08")) throw failure
    if (consumer == TransferEventConsumer.NOTIFICATIONS && sql.sqlState !in permanentReplayStates) throw failure
    recordFailure(attempt)
  }

  private fun recordFailure(attempt: UUID): String {
    check(jdbc.queryForObject("select ${consumer.schema}.fail_replay(?)", Boolean::class.java, attempt) == true)
    return "FAILED"
  }
}

data class ReplayResult(val attempt: UUID?, val outcome: String)

private val permanentReplayStates = setOf("F4301", "F4302", "F4303", "22007", "22008", "22021")
