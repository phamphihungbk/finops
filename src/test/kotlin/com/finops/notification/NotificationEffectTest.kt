package com.finops.notification

import com.finops.eventdelivery.CompletionConflict
import com.finops.eventdelivery.TransferCompletedCodec
import com.finops.notification.internal.NotificationDatabase
import com.finops.shared.sqlState
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

internal class NotificationEffectTest : NotificationFixture() {
  @Test
  fun `NT-09 NT-10 validated event and equivalent JSON commit one immutable effect`() {
    val env = environment()
    val event = newEvent()
    val financial = observer.capture()
    val before = observedTime()
    send(env.completion, event, partition = 0)
    NotificationDatabase(env.settings.database).use { database ->
      running(notifyListener(env, database)) {
        await("first notification commit") { offset(env) == 1L }
        val original = checkNotNull(effect(event))
        val equivalent = """
          {"transferId":"${event.transferId}", "schemaVersion":1, "occurredAt":"2026-12-03T12:00:00.123456+01:00",
           "eventType":"TransferCompleted", "eventId":"${event.eventId}"}
        """.trimIndent()
        send(env.completion, event, value = equivalent.toByteArray(), partition = 0)
        await("duplicate acknowledgment") { offset(env) == 2L }
        assertThat(effect(event)).isEqualTo(original)
        assertThat(receipt(event)).isEqualTo(1)
        assertThat(original).containsEntry("event_id", event.eventId).containsEntry("transfer_id", event.transferId)
        assertThat((original["occurred_at"] as java.sql.Timestamp).toInstant()).isEqualTo(event.occurredAt)
        assertThat((original["recorded_at"] as java.sql.Timestamp).toInstant()).isBetween(before, observedTime())
        assertThat(observer.capture()).isEqualTo(financial)
      }
    }
  }

  @Test
  fun `NT-11 NT-12 NT-24 both identity conflicts preserve the effect and quarantine the original bytes`() {
    val env = environment()
    val event = newEvent()
    send(env.completion, event, partition = 0)
    val changed = event.copy(occurredAt = event.occurredAt.plusSeconds(1))
    val different = event.copy(eventId = UUID.randomUUID())
    send(env.completion, changed, partition = 0)
    send(env.completion, different, partition = 0)
    NotificationDatabase(env.settings.database).use { database ->
      running(notifyListener(env, database)) {
        await("both conflicts acknowledged") { offset(env) == 3L }
        val quarantined = quarantine(env)
        assertThat(quarantined.map { it["failure_code"] }).containsExactly("EVENT_ID_CONFLICT", "TRANSFER_ID_CONFLICT")
        assertThat(quarantined.first()["original_value"] as ByteArray).isEqualTo(TransferCompletedCodec.encode(changed))
        assertThat(receipt(different)).isZero()
        assertThat(effect(event)?.get("event_id")).isEqualTo(event.eventId)
      }
    }
  }

  @Test
  fun `NT-04 NT-24 strict schema failures are quarantined without creating a receipt`() {
    val env = environment()
    val event = newEvent()
    val wire = TransferCompletedCodec.encode(event).decodeToString()
    val invalid =
      listOf("{", wire.dropLast(1) + ",\"extra\":true}", wire.replace("\"schemaVersion\":1", "\"schemaVersion\":2"))
    for (value in invalid) send(env.completion, event, value.toByteArray(), partition = 0)
    send(env.completion, event, key = UUID.randomUUID().toString().toByteArray(), partition = 0)
    NotificationDatabase(env.settings.database).use { database ->
      running(notifyListener(env, database)) {
        await("invalid records quarantined") { offset(env) == 4L }
        assertThat(quarantine(env).map { it["failure_code"] }).containsOnly("INVALID_RECORD").hasSize(4)
        assertThat(effect(event)).isNull()
        assertThat(receipt(event)).isZero()
      }
    }
  }

  @Test
  fun `NT-03 actual runtime login can execute its guard and cannot access other consumer or financial data`() {
    val env = environment()
    val event = newEvent()
    withNotification(env) { it.process(event) }
    connection(env).use { role ->
      val sql = JdbcTemplate(SingleConnectionDataSource(role, true))
      val denied = listOf(
        "select * from finops.transfer",
        "select * from finops.ledger_posting",
        "select * from finops.outbox_event",
        "select * from finops_delivery.transfer_completion",
        "select finops_delivery.apply_completion(null, null, null)",
        "select * from finops_notifications.quarantine",
        "insert into finops_notifications.consumer_receipt values ('notifications', gen_random_uuid())",
        "update finops_notifications.notification set recorded_at = clock_timestamp()",
        "delete from finops_notifications.notification",
        "select * from finops_notifications.begin_replay(1, 'forbidden')",
      )
      for (statement in denied) assertThat(catchThrowable { sql.execute(statement) }?.sqlState()).isEqualTo("42501")
    }
    assertThat(receipt(event)).isEqualTo(1)
    assertThat(effect(event)).isNotNull()
  }

  @Test
  fun `NT-13 NT-14 contending database attempts wait for the receipt or the unique transfer winner`() {
    val env = environment()
    for (duplicate in listOf(true, false)) {
      val first = newEvent()
      val second = if (duplicate) first else first.copy(eventId = UUID.randomUUID())
      connection(env).use { blocker ->
        blocker.autoCommit = false
        val sql = JdbcTemplate(SingleConnectionDataSource(blocker, true))
        sql.queryForObject(
          "select finops_notifications.apply_notification(?, ?, ?)",
          String::class.java,
          first.eventId,
          first.transferId,
          first.occurredAt.atOffset(ZoneOffset.UTC),
        )
        val pid = checkNotNull(sql.queryForObject("select pg_backend_pid()", Int::class.java))
        withNotification(env) { store ->
          Executors.newSingleThreadExecutor().use { workers ->
            val candidate = workers.submit<Throwable?> { catchThrowable { store.process(second) } }
            try {
              awaitWaiter(pid)
              assertThat(effect(first)).isNull()
            } finally {
              blocker.commit()
            }
            val result = candidate.get(10, SECONDS)
            if (duplicate) {
              assertThat(result).isNull()
            } else {
              assertThat(result).isInstanceOf(CompletionConflict::class.java)
            }
          }
        }
      }
      assertThat(effect(first)?.get("event_id")).isEqualTo(first.eventId)
      assertThat(receipt(second)).isEqualTo(if (duplicate) 1 else 0)
    }
  }

  private fun observedTime() = checkNotNull(
    observer.jdbc.queryForObject(
      "select clock_timestamp()",
      { row, _ -> row.getObject(1, OffsetDateTime::class.java) },
    ),
  ).toInstant()
}
