package com.finops.notification

import com.finops.eventdelivery.CompletionConflict
import com.finops.eventdelivery.TransferCompletedV1
import com.finops.eventoperator.runRecoveryCli
import com.finops.notification.internal.NotificationDatabase
import com.finops.shared.sqlState
import com.finops.transfercompletion.AuthenticatedKafka
import java.sql.Connection
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit.SECONDS
import org.apache.kafka.clients.admin.RecordsToDelete
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

internal class NotificationReplayTest : NotificationFixture() {
  @Test
  fun `NT-29 CLI replay commits effect and authenticated audit without advancing offsets`() {
    val env = environment()
    val event = newEvent()
    val entry = prepareReplay(env, event)
    val positions = listOf(offset(env), groupOffset(env.completion, 0))
    val output = captureCli {
      runRecoveryCli(
        listOf("replay-notification", entry.toString(), "confirmed test fix"),
        operator(env, NOTIFICATION_REPLAY),
      )
    }
    assertThat(output).contains("APPLIED")
    assertThat(effect(event)).isNotNull()
    assertThat(receipt(event)).isEqualTo(1)
    assertThat(quarantine(env).single()["resolved_at"]).isNotNull()
    assertThat(audit(entry).single())
      .containsEntry(
        "actor",
        NOTIFICATION_REPLAY,
      ).containsEntry("reason", "confirmed test fix").containsEntry("outcome", "APPLIED")
    assertThat(listOf(offset(env), groupOffset(env.completion, 0))).isEqualTo(positions)
  }

  @Test
  fun `NT-29 replay audit commit failure rolls back the effect and resolution together`() {
    val env = environment()
    val event = newEvent()
    val entry = prepareReplay(env, event)
    jdbc.execute(
      """
      create function finops_notifications.test_replay_fault() returns trigger language plpgsql as $$
      begin raise exception 'test loss before commit' using errcode = '40001'; end $$;
      create trigger test_replay_fault before update on finops_notifications.replay_audit
        for each row when (new.outcome = 'APPLIED') execute function finops_notifications.test_replay_fault();
      """.trimIndent(),
    )
    try {
      assertThat(catchThrowable { replay(env, entry) }?.sqlState()).isEqualTo("40001")
      assertThat(effect(event)).isNull()
      assertThat(receipt(event)).isZero()
      assertThat(quarantine(env).single()["resolved_at"]).isNull()
      assertThat(audit(entry).single()["outcome"]).isEqualTo("STARTED")
    } finally {
      jdbc.execute("drop trigger test_replay_fault on finops_notifications.replay_audit")
      jdbc.execute("drop function finops_notifications.test_replay_fault()")
    }
    assertThat(replay(env, entry)).isEqualTo("APPLIED")
    assertThat(audit(entry).map { it["outcome"] }).containsExactly("INTERRUPTED", "APPLIED")
    assertThat(offset(env)).isEqualTo(1L)
  }

  @Test
  fun `NT-30 exact duplicate replay preserves the original notification and its timestamp`() {
    val env = environment()
    val event = newEvent()
    val entry = prepareReplay(env, event)
    withNotification(env) { it.process(event) }
    val original = checkNotNull(effect(event))
    assertThat(replay(env, entry)).isEqualTo("DUPLICATE")
    assertThat(effect(event)).isEqualTo(original)
    assertThat(quarantine(env).single()["resolved_at"]).isNotNull()
    assertThat(audit(entry).single()["outcome"]).isEqualTo("DUPLICATE")
    assertThat(offset(env)).isEqualTo(1L)
  }

  @Test
  fun `NT-31 strict replay fails on a permanently invalid original and leaves the entry unresolved`() {
    val env = environment()
    val event = newEvent()
    val entry = prepareReplay(env, event, invalid = true)
    assertThat(replay(env, entry)).isEqualTo("FAILED")
    assertThat(quarantine(env).single()["resolved_at"]).isNull()
    assertThat(audit(entry).single()["outcome"]).isEqualTo("FAILED")
    assertThat(effect(event)).isNull()
    assertThat(offset(env)).isEqualTo(1L)
  }

  @Test
  fun `NT-32 NT-33 overlapping requests are audited and disconnected owners cannot resume their attempts`() {
    val env = environment()
    val event = newEvent()
    val entry = prepareReplay(env, event)
    val former: UUID
    connection(env, NOTIFICATION_REPLAY).use { owner ->
      former = begin(owner, entry)
      assertThat(replay(env, entry)).isEqualTo("REPLAY_IN_PROGRESS")
      assertThat(audit(entry).map { it["outcome"] }).containsExactly("STARTED", "REPLAY_IN_PROGRESS")
      assertThat(effect(event)).isNull()
    }
    connection(env, NOTIFICATION_REPLAY).use { successor ->
      assertThat(catchThrowable { commit(successor, former, event) }?.sqlState()).isEqualTo("42501")
      assertThat(NotificationReplay(successor).replay(entry, "fresh authorized attempt").outcome).isEqualTo("APPLIED")
    }
    assertThat(audit(entry).map { it["outcome"] }).containsExactly("INTERRUPTED", "REPLAY_IN_PROGRESS", "APPLIED")
    assertThat(receipt(event)).isEqualTo(1)
  }

  @Test
  fun `NT-34 lost result after successful commit preserves the audit and does not apply the effect again`() {
    val env = environment()
    val event = newEvent()
    val entry = prepareReplay(env, event)
    connection(env, NOTIFICATION_REPLAY).use { owner ->
      commit(owner, begin(owner, entry), event)
      // Close the owner without using the result to model an interrupted response.
    }
    val original = checkNotNull(effect(event))
    assertThat(replay(env, entry)).isEqualTo("ALREADY_RESOLVED")
    assertThat(audit(entry).map { it["outcome"] }).containsExactly("APPLIED", "ALREADY_RESOLVED")
    assertThat(effect(event)).isEqualTo(original)
    assertThat(offset(env)).isEqualTo(1L)
  }

  @Test
  fun `NT-35 replay role cannot bypass original bytes, audit login, or other consumer permissions`() {
    val env = environment()
    val event = newEvent()
    val entry = prepareReplay(env, event)
    connection(env).use { role ->
      assertThat(
        catchThrowable {
          NotificationReplay(role).replay(entry, "not allowed")
        }?.sqlState(),
      ).isEqualTo("42501")
    }
    connection(env, NOTIFICATION_REPLAY).use { role ->
      val sql = JdbcTemplate(SingleConnectionDataSource(role, true))
      val attempt = begin(role, entry)
      val replacement = event.copy(eventId = UUID.randomUUID())
      assertThat(catchThrowable { commit(role, attempt, replacement) }?.sqlState()).isEqualTo("F4303")
      for (statement in listOf(
        "select * from finops_delivery.begin_replay(1, 'wrong consumer')",
        "select finops_notifications.apply_notification(null, null, null)",
        "update finops_notifications.replay_audit set actor = 'somebody_else'",
        "select original_value from finops_notifications.quarantine",
      )) {
        assertThat(catchThrowable { sql.execute(statement) }?.sqlState()).isEqualTo("42501")
      }
    }
    assertThat(effect(event)).isNull()
    assertThat(audit(entry).single()["actor"]).isEqualTo(NOTIFICATION_REPLAY)
  }

  @Test
  fun `NT-36 NT-38 retention and restart preserve durable state while diagnostics exclude raw bytes`() {
    val env = environment()
    val valid = newEvent()
    withNotification(env) { it.process(valid) }
    val entry = prepareReplay(env, newEvent(), invalid = true)
    assertThat(replay(env, entry)).isEqualTo("FAILED")
    AuthenticatedKafka.admin().use {
      val partition = TopicPartition(env.settings.topic, 0)
      it.deleteRecords(mapOf(partition to RecordsToDelete.beforeOffset(1))).all().get(10, SECONDS)
    }
    NotificationDatabase(env.settings.database).use { database ->
      val listener = notifyListener(env, database)
      running(listener) {
        await("retained position assigned after expiration") { listener.assignedPartitions?.size == 2 }
        assertThat(receipt(valid)).isEqualTo(1)
        assertThat(effect(valid)).isNotNull()
        assertThat(quarantine(env).single()["original_value"] as ByteArray).containsExactly(123)
        assertThat(audit(entry).single()["outcome"]).isEqualTo("FAILED")
      }
    }
    val output = captureCli {
      val operator = operator(env, NOTIFICATION_DIAGNOSTIC)
      runRecoveryCli(listOf("inspect", "notification-quarantine"), operator)
      runRecoveryCli(listOf("inspect", "notification-replays"), operator)
    }
    assertThat(output).contains("notifications", "INVALID_RECORD", "FAILED")
      .doesNotContain("original_value", "original_key")
  }

  private fun prepareReplay(env: NotificationEnvironment, event: TransferCompletedV1, invalid: Boolean = false): Long {
    if (invalid) {
      send(env.completion, event, value = byteArrayOf(123), partition = 0)
    } else {
      send(env.completion, event, partition = 0)
    }
    NotificationDatabase(env.settings.database).use { database ->
      running(notifyListener(env, database) { throw CompletionConflict("EVENT_ID_CONFLICT") }) {
        await("source offset after quarantine") { offset(env) == 1L }
      }
    }
    return quarantine(env).single()["quarantine_id"] as Long
  }

  private fun begin(connection: Connection, entry: Long): UUID = checkNotNull(
    JdbcTemplate(SingleConnectionDataSource(connection, true)).queryForObject(
      "select attempt from finops_notifications.begin_replay(?, 'first authorized attempt')",
      UUID::class.java,
      entry,
    ),
  )

  private fun commit(connection: Connection, attempt: UUID, event: TransferCompletedV1): String? =
    JdbcTemplate(SingleConnectionDataSource(connection, true)).queryForObject(
      "select finops_notifications.commit_replay(?, ?, ?, ?)",
      String::class.java,
      attempt,
      event.eventId,
      event.transferId,
      event.occurredAt.atOffset(ZoneOffset.UTC),
    )

  private fun operator(env: NotificationEnvironment, role: String) = mapOf(
    "FINOPS_OPERATOR_DB_URL" to env.settings.database.url,
    "FINOPS_OPERATOR_DB_USER" to role,
    "FINOPS_OPERATOR_DB_PASSWORD" to NOTIFICATION_TEST_PASSWORD,
  )

  private fun replay(env: NotificationEnvironment, entry: Long) =
    connection(env, NOTIFICATION_REPLAY).use { NotificationReplay(it).replay(entry, "operator verification").outcome }
}
