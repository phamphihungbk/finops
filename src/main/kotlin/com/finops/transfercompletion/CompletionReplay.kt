package com.finops.transfercompletion

import com.finops.transfercompletion.internal.InvalidCompletionRecord
import com.finops.transfercompletion.internal.decodeCompletion
import java.sql.Connection
import java.sql.SQLException
import java.time.ZoneOffset
import java.util.UUID
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

/** Owns neither connection creation nor credentials. The caller must close the dedicated connection. */
class CompletionReplay(connection: Connection) {
  private val jdbc = JdbcTemplate(SingleConnectionDataSource(connection, true))

  fun replay(quarantineId: Long, reason: String): ReplayResult {
    val admission = checkNotNull(
      jdbc.queryForObject(
        "select * from finops_delivery.begin_replay(?, ?)",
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
        "select * from finops_delivery.replay_record(?)",
        { row, _ -> row.getBytes("original_key") to row.getBytes("original_value") },
        attempt,
      ),
    )
    val event = decodeCompletion(original.first, original.second)
    checkNotNull(
      jdbc.queryForObject(
        "select finops_delivery.commit_replay(?, ?, ?, ?)",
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
    recordFailure(attempt)
  }

  private fun recordFailure(attempt: UUID): String {
    check(jdbc.queryForObject("select finops_delivery.fail_replay(?)", Boolean::class.java, attempt) == true)
    return "FAILED"
  }
}

data class ReplayResult(val attempt: UUID?, val outcome: String)
