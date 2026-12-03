package com.finops.transfercompletion

import com.finops.eventdelivery.TransferCompletedCodec
import com.finops.eventdelivery.TransferCompletedV1
import com.finops.transfercompletion.internal.completionListener
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource

internal class KafkaConsumerProcessingIntegrationTest : KafkaDeliveryFixture() {
  @Test
  fun `validated event alone creates an atomic receipt and projection and then commits offset`() {
    val settings = settings()
    val event = newEvent()
    val metadata = send(settings, event)
    val differentlyFormatted = """
      {"transferId":"${event.transferId}","schemaVersion":1,"occurredAt":"2026-12-03T12:00:00.123456+01:00",
       "eventType":"TransferCompleted","eventId":"${event.eventId}"}
    """.trimIndent().toByteArray()
    send(settings, event, differentlyFormatted)
    val financial = observer.capture()
    withDatabase(settings) { store ->
      val listener = completionListener(settings, process = store::process)
      listener.start()
      try {
        await("offset after exact logical duplicate") { groupOffset(settings, metadata.partition()) == 2L }
        assertThat(receiptCount(event)).isEqualTo(1)
        assertThat(projectionCount(event)).isEqualTo(1)
        val occurrence = jdbc.queryForObject(
          "select occurred_at from finops_delivery.transfer_completion where transfer_id = ?",
          OffsetDateTime::class.java,
          event.transferId,
        )
        assertThat(occurrence?.toInstant()).isEqualTo(event.occurredAt)
        assertThat(observer.capture()).isEqualTo(financial)
      } finally {
        listener.stop()
      }
    }
  }

  @Test
  fun `both identity conflicts quarantine and preserve the committed effect`() {
    for (reuseId in listOf(true, false)) {
      val settings = settings()
      val first = newEvent()
      val altered = if (reuseId) {
        first.copy(occurredAt = first.occurredAt.plusSeconds(1))
      } else {
        first.copy(eventId = UUID.randomUUID())
      }
      val metadata = send(settings, first)
      send(settings, altered)
      withDatabase(settings) { store ->
        val listener = completionListener(settings, process = store::process)
        listener.start()
        try {
          await("identity conflict quarantined") { groupOffset(settings, metadata.partition()) == 2L }
          assertThat(quarantineCount(settings)).isEqualTo(1)
          assertThat(receiptCount(first)).isEqualTo(1)
          if (!reuseId) assertThat(receiptCount(altered)).isZero()
          assertThat(projectionCount(first)).isEqualTo(1)
        } finally {
          listener.stop()
        }
      }
    }
  }

  @Test
  fun `projection fault rolls back receipt and blocks without advancing the offset`() {
    val settings = settings()
    val event = newEvent()
    val metadata = send(settings, event)
    jdbc.execute(
      """
      create function finops_delivery.test_projection_fault() returns trigger language plpgsql as $$
      begin
        raise exception 'test projection failure';
      end;
      $$;
      create trigger test_projection_fault before insert on finops_delivery.transfer_completion
        for each row execute function finops_delivery.test_projection_fault();
      """.trimIndent(),
    )
    try {
      withDatabase(settings) { store ->
        val listener = completionListener(settings, process = store::process)
        listener.start()
        try {
          val partition = org.apache.kafka.common.TopicPartition(settings.topic, metadata.partition())
          await("partition to block on database fault") { listener.isPartitionPaused(partition) }
          assertThat(receiptCount(event)).isZero()
          assertThat(projectionCount(event)).isZero()
          assertThat(groupOffset(settings, metadata.partition())).isNull()
        } finally {
          listener.stop()
        }
      }
    } finally {
      jdbc.execute(
        "drop trigger test_projection_fault on finops_delivery.transfer_completion; " +
          "drop function finops_delivery.test_projection_fault()",
      )
    }
  }

  @Test
  fun `malformed broker record is quarantined before any receipt or projection is written`() {
    val event = newEvent()
    for ((key, value) in invalidRecords(event)) {
      val settings = settings()
      val metadata = send(settings, event, value, key)
      val enteredStore = AtomicBoolean()
      withDatabase(settings) { store ->
        val listener = completionListener(settings) {
          enteredStore.set(true)
          store.process(it)
        }
        listener.start()
        try {
          await("advance after durable quarantine") { groupOffset(settings, metadata.partition()) == 1L }
          assertThat(quarantineCount(settings)).isEqualTo(1)
          assertThat(receiptCount(event)).isZero()
          assertThat(projectionCount(event)).isZero()
          assertThat(enteredStore).isFalse()
        } finally {
          listener.stop()
        }
      }
    }
  }

  @Test
  fun `consumer login can only insert and read its own storage`() {
    val settings = settings()
    val event = newEvent()
    withDatabase(settings) { it.process(event) }
    val database = settings.database
    val restricted = JdbcTemplate(DriverManagerDataSource(database.url, database.username, database.password))
    for (sql in listOf(
      "select * from finops.transfer",
      "select * from finops.ledger_posting",
      "select * from finops.outbox_event",
      "select original_value from finops_delivery.quarantine",
      "delete from finops.transfer",
      "update finops.ledger_account_balance set booked_minor = 0",
      "delete from finops.outbox_event",
      "delete from finops_delivery.consumer_receipt",
      "update finops_delivery.transfer_completion set occurred_at = now()",
      "truncate finops_delivery.transfer_completion",
    )) {
      assertThatThrownBy { restricted.execute(sql) }.hasStackTraceContaining("permission denied")
    }
    assertThat(receiptCount(event)).isEqualTo(1)
    assertThat(projectionCount(event)).isEqualTo(1)
  }

  private fun invalidRecords(event: TransferCompletedV1): List<Pair<ByteArray?, ByteArray>> {
    val key = event.transferId.toString().toByteArray()
    val valid = TransferCompletedCodec.encode(event).toString(Charsets.UTF_8)
    val variants = listOf(
      valid + "{}",
      valid.replace("\"eventType\":\"TransferCompleted\",", ""),
      valid.replace("\"schemaVersion\":1", "\"schemaVersion\":1,\"schemaVersion\":1"),
      valid.dropLast(1) + ",\"currency\":\"EUR\"}",
      valid.replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\""),
      valid.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
      valid.replace("TransferCompleted", "TransferReversed"),
      valid.replace(event.eventId.toString(), "bad-uuid"),
      valid.replace("2026-12-03T11:00:00.123456Z", "2026-12-03T11:00:00.123456001Z"),
      valid.replace("2026-12-03T11:00:00.123456Z", "+294277-01-01T00:00:00Z"),
    ).map { key to it.toByteArray() }
    return variants + listOf(
      key to byteArrayOf(0xC3.toByte(), 0x28),
      null to valid.toByteArray(),
      "wrong-key".toByteArray() to valid.toByteArray(),
    )
  }
}
