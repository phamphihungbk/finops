package com.finops.transfercompletion

import com.finops.eventdelivery.RecoveryMetrics
import com.finops.eventdelivery.TransferCompletedV1
import com.finops.eventoperator.runRecoveryCli
import com.finops.transfercompletion.internal.CompletionConflict
import com.finops.transfercompletion.internal.completionListener
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.sql.DriverManager
import java.sql.SQLException
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.SingleConnectionDataSource

@ExtendWith(OutputCaptureExtension::class)
internal class KafkaRecoveryIntegrationTest : KafkaDeliveryFixture() {
  @Test
  fun `retry blocks only one partition and resumes after its dependency recovers`() {
    val settings = settings()
    settings.consumerRetry.firstMillis = 100
    settings.consumerRetry.secondMillis = 150
    settings.consumerRetry.probeMillis = 250
    val failed = newEvent()
    val following = newEvent()
    val healthy = newEvent()
    send(settings, failed, partition = 0)
    send(settings, following, partition = 0)
    send(settings, healthy, partition = 1)
    val dependencyUp = AtomicBoolean(false)
    val attempts = AtomicInteger()
    withDatabase(settings) { store ->
      val listener = completionListener(settings) { event ->
        if (event == failed) {
          attempts.incrementAndGet()
          if (!dependencyUp.get()) throw SQLException("test connection unavailable", "08006")
        }
        store.process(event)
      }
      listener.start()
      try {
        await("healthy partition and slow probes") { groupOffset(settings, 1) == 1L && attempts.get() >= 4 }
        assertThat(groupOffset(settings, 0)).isNull()
        assertThat(receiptCount(following)).isZero()
        assertThat(quarantineCount(settings)).isZero()
        dependencyUp.set(true)
        await("source-order retries") { groupOffset(settings, 0) == 2L }
        assertThat(receiptCount(failed)).isEqualTo(1)
        assertThat(receiptCount(following)).isEqualTo(1)
      } finally {
        listener.stop()
      }
    }
  }

  @Test
  fun `quarantine rollback blocks the offset and operator-corrected redelivery commits the original bytes`() {
    val settings = settings()
    val event = newEvent()
    val bytes = byteArrayOf(0xC3.toByte(), 0x28)
    val metadata = send(settings, event, bytes)
    val partition = TopicPartition(settings.topic, metadata.partition())
    installQuarantineFailure()
    withDatabase(settings) { store ->
      val listener = completionListener(settings, process = store::process)
      listener.start()
      try {
        await("quarantine commit fault blocks partition") { listener.isPartitionPaused(partition) }
        assertThat(groupOffset(settings, metadata.partition())).isNull()
        assertThat(quarantineCount(settings)).isZero()
      } finally {
        listener.stop()
        jdbc.execute("drop trigger quarantine_fault on finops_delivery.quarantine")
        jdbc.execute("drop function finops_delivery.quarantine_fault()")
      }
      val second = completionListener(settings, process = store::process)
      second.start()
      try {
        await("quarantine commits") { groupOffset(settings, metadata.partition()) == 1L }
        val stored = jdbc.queryForObject(
          "select original_value from finops_delivery.quarantine where topic_name = ?",
          ByteArray::class.java,
          settings.topic,
        )
        assertThat(stored).isEqualTo(bytes)
        assertThat(quarantineCount(settings)).isEqualTo(1)
      } finally {
        second.stop()
      }
    }
  }

  @Test
  fun `overlapping replay is audited and abandoned replay can be resolved without moving live offsets`() {
    val settings = settings()
    val event = newEvent()
    val metadata = send(settings, event)
    val financial = observer.capture()
    val entered = CountDownLatch(1)
    val listener = completionListener(settings) {
      entered.countDown()
      throw CompletionConflict("EVENT_ID_CONFLICT")
    }
    listener.start()
    try {
      check(entered.await(12, SECONDS))
      await("live quarantine committed") { groupOffset(settings, metadata.partition()) == 1L }
    } finally {
      listener.stop()
    }
    val entry = quarantineId(settings.topic)
    grantReplayRole()
    abandonAfterOverlap(settings.database.url, entry, event)
    replayConnection(settings.database.url).use { next ->
      assertThat(CompletionReplay(next).replay(entry, "verified fix").outcome).isEqualTo("APPLIED")
    }
    replayConnection(settings.database.url).use { next ->
      assertThat(CompletionReplay(next).replay(entry, "lost response").outcome).isEqualTo("ALREADY_RESOLVED")
    }
    assertReplayEvidence(entry, event.eventId)
    assertThat(observer.capture()).isEqualTo(financial)
    assertThat(groupOffset(settings, metadata.partition())).isEqualTo(1L)
  }

  @Test
  fun `offset failure after quarantine commit reuses persisted evidence and blocks on a byte mismatch`(
    output: CapturedOutput,
  ) {
    for (mismatch in listOf(false, true)) {
      val settings = settings()
      val event = newEvent()
      val metadata = send(settings, event, byteArrayOf(0xC3.toByte(), 0x28))
      val firstCommit = AtomicBoolean(true)
      val partition = TopicPartition(settings.topic, metadata.partition())
      val listener = completionListener(settings, afterProcessing = {
        if (firstCommit.getAndSet(false)) {
          assertThat(groupOffset(settings, metadata.partition())).isNull()
          assertThat(quarantineCount(settings)).isEqualTo(1)
          if (mismatch) {
            jdbc.update(
              "update finops_delivery.quarantine set original_value = ? where topic_name = ?",
              byteArrayOf(1),
              settings.topic,
            )
          }
          throw SQLException("test failure after quarantine commit", "08006")
        }
      }) { error("Malformed record reached the consumer store") }
      listener.start()
      try {
        if (mismatch) {
          await("retry completed and detected different bytes") {
            output.out.contains("QuarantineMismatch") && listener.isPartitionPaused(partition)
          }
          assertThat(groupOffset(settings, metadata.partition())).isNull()
        } else {
          await("matching quarantine redelivery") { groupOffset(settings, metadata.partition()) == 1L }
        }
        assertThat(quarantineCount(settings)).isEqualTo(1)
        assertThat(receiptCount(event)).isZero()
      } finally {
        listener.stop()
      }
    }
  }

  @Test
  fun `operator CLI records duplicate and failed replays without changing the source group`(output: CapturedOutput) {
    val settings = settings()
    val duplicate = newEvent()
    val invalid = newEvent()
    send(settings, duplicate, partition = 0)
    send(settings, invalid, byteArrayOf(0x28), partition = 1)
    withDatabase(settings) { store ->
      val listener = completionListener(settings) { event ->
        store.process(event)
        throw CompletionConflict("EVENT_ID_CONFLICT")
      }
      listener.start()
      try {
        await("both entries quarantined") { groupOffset(settings, 0) == 1L && groupOffset(settings, 1) == 1L }
      } finally {
        listener.stop()
      }
    }
    grantReplayRole()
    val environment = mapOf(
      "FINOPS_OPERATOR_DB_URL" to settings.database.url,
      "FINOPS_OPERATOR_DB_USER" to "replay_test",
      "FINOPS_OPERATOR_DB_PASSWORD" to "replay-test",
    )
    val entries = jdbc.queryForList(
      "select quarantine_id from finops_delivery.quarantine where topic_name = ? order by partition_id",
      Long::class.java,
      settings.topic,
    )
    entries.forEach { id -> runRecoveryCli(listOf("replay", id.toString(), "operator reviewed"), environment) }
    assertThat(output.out).contains("outcome=DUPLICATE", "outcome=FAILED")
    assertThat(receiptCount(duplicate)).isEqualTo(1)
    assertThat(receiptCount(invalid)).isZero()
    assertThat(groupOffset(settings, 0)).isEqualTo(1L)
    assertThat(groupOffset(settings, 1)).isEqualTo(1L)
  }

  @Test
  fun `diagnostic CLI and recovery metrics expose durable evidence without the payload`(output: CapturedOutput) {
    val settings = settings()
    val event = newEvent()
    val privateBytes = "synthetic private bytes".toByteArray()
    send(settings, event, privateBytes, partition = 0)
    val listener = completionListener(settings) { error("Malformed payload reached consumer effect") }
    listener.start()
    try {
      await("diagnosable quarantine") { groupOffset(settings, 0) == 1L }
    } finally {
      listener.stop()
    }
    val diagnostic = diagnosticEnvironment(settings.database.url)
    runRecoveryCli(listOf("inspect", "quarantine"), diagnostic)
    assertThat(
      output.out,
    ).contains("INVALID_RECORD", settings.topic).doesNotContain(privateBytes.toString(Charsets.UTF_8))
    val source = DriverManagerDataSource(settings.database.url, settings.database.username, settings.database.password)
    val registry = SimpleMeterRegistry()
    try {
      RecoveryMetrics(source, false).bindTo(registry)
      assertThat(registry.get("finops.kafka.quarantine.unresolved").gauge().value()).isGreaterThanOrEqualTo(1.0)
      assertThat(registry.find("finops.kafka.replay.attempts").tag("outcome", "applied").gauge()).isNotNull()
    } finally {
      registry.close()
    }
    assertThat(groupOffset(settings, 0)).isEqualTo(1L)
  }

  private fun diagnosticEnvironment(url: String): Map<String, String> {
    jdbc.execute(
      """
      create role diagnosis_test login password 'diagnosis-test';
      grant usage on schema finops_delivery to diagnosis_test;
      grant select on finops_delivery.quarantine_status to diagnosis_test;
      """.trimIndent(),
    )
    return mapOf(
      "FINOPS_OPERATOR_DB_URL" to url,
      "FINOPS_OPERATOR_DB_USER" to "diagnosis_test",
      "FINOPS_OPERATOR_DB_PASSWORD" to "diagnosis-test",
    )
  }

  private fun abandonAfterOverlap(url: String, entry: Long, event: TransferCompletedV1) {
    replayConnection(url).use { first ->
      val connection = JdbcTemplate(SingleConnectionDataSource(first, true))
      val active = connection.queryForMap("select * from finops_delivery.begin_replay(?, 'first operator')", entry)
      assertThat(active["result"]).isEqualTo("STARTED")
      replayConnection(url).use { second ->
        assertThat(CompletionReplay(second).replay(entry, "overlap").outcome).isEqualTo("REPLAY_IN_PROGRESS")
        assertThatThrownBy {
          second.createStatement().use { it.execute("select finops.release_outbox_event(null,null)") }
        }
          .hasMessageContaining("permission denied")
      }
      first.autoCommit = false
      assertThat(
        connection.queryForObject(
          "select finops_delivery.commit_replay(?, ?, ?, ?)",
          String::class.java,
          active["attempt"],
          event.eventId,
          event.transferId,
          event.occurredAt.atOffset(ZoneOffset.UTC),
        ),
      ).isEqualTo("APPLIED")
      assertThat(receiptCount(event)).isZero()
    }
  }

  private fun installQuarantineFailure() {
    jdbc.execute(
      """
      create function finops_delivery.quarantine_fault() returns trigger language plpgsql as $$
      begin raise exception 'test quarantine commit failure'; end;
      $$;
      create constraint trigger quarantine_fault after insert on finops_delivery.quarantine
      deferrable initially deferred for each row execute function finops_delivery.quarantine_fault()
      """.trimIndent(),
    )
  }

  private fun quarantineId(topic: String): Long = checkNotNull(
    jdbc.queryForObject(
      "select quarantine_id from finops_delivery.quarantine where topic_name = ?",
      Long::class.java,
      topic,
    ),
  )

  private fun grantReplayRole() {
    jdbc.execute(
      """
      do $$ begin
        if not exists (select 1 from pg_roles where rolname = 'replay_test') then
          create role replay_test login password 'replay-test';
        end if;
      end $$;
      grant usage on schema finops_delivery, finops to replay_test;
      grant execute on function finops_delivery.begin_replay(bigint,text), finops_delivery.replay_record(uuid),
        finops_delivery.commit_replay(uuid,uuid,uuid,timestamptz), finops_delivery.fail_replay(uuid) to replay_test;
      """.trimIndent(),
    )
  }

  private fun replayConnection(url: String) = DriverManager.getConnection(url, "replay_test", "replay-test")

  private fun assertReplayEvidence(entry: Long, eventId: UUID) {
    val audit = jdbc.queryForList(
      "select actor, outcome from finops_delivery.replay_audit where quarantine_id = ?",
      entry,
    )
    assertThat(audit.map { it["actor"] }.toSet()).containsExactly("replay_test")
    assertThat(audit.map { it["outcome"] }).containsExactlyInAnyOrder(
      "INTERRUPTED",
      "REPLAY_IN_PROGRESS",
      "APPLIED",
      "ALREADY_RESOLVED",
    )
    assertThat(
      jdbc.queryForObject(
        "select count(*) from finops_delivery.transfer_completion where event_id = ?",
        Int::class.java,
        eventId,
      ),
    ).isEqualTo(1)
  }
}
