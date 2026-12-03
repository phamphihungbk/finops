package com.finops.outbox

import com.finops.outbox.internal.OutboxAcknowledgment
import com.finops.outbox.internal.OutboxAcknowledgment.ACKNOWLEDGED
import com.finops.outbox.internal.OutboxAcknowledgment.NOT_CURRENT_CLAIM
import com.finops.outbox.internal.OutboxWorker
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor
import org.springframework.transaction.IllegalTransactionStateException

internal class OutboxWorkerIntegrationTest : OutboxFixture() {
  @Autowired
  private lateinit var worker: OutboxWorker

  @Autowired
  private lateinit var context: ApplicationContext

  @Test
  fun `claim validates bounds without writes and rows stay pending without a poller`() {
    val event = event(post())
    val before = observer.capture()
    for ((batch, lease) in listOf(0 to 1000, 101 to 1000, 1 to 999, 100 to 300_001)) {
      assertThatThrownBy { worker.claim(batch, lease) }.hasStackTraceContaining("Invalid outbox claim")
      assertThat(observer.capture()).isEqualTo(before)
    }
    assertThat(context.getBeansOfType(ScheduledAnnotationBeanPostProcessor::class.java)).isEmpty()
    val claim = worker.claim(100, 300_000).single()
    assertThat(claim.event.eventId).isEqualTo(event)
    assertThat(worker.claim(1, 1000)).isEmpty()
  }

  @Test
  fun `competing workers skip locked rows and break recording-time ties by event ID`() {
    val events = List(3) { event(post()) }.sortedBy(UUID::toString)
    jdbc.update(
      "update finops.outbox_event set recorded_at = '2026-01-01' where event_id in (?, ?, ?)",
      events[0],
      events[1],
      events[2],
    )
    Executors.newSingleThreadExecutor().use { threads ->
      tx.executeWithoutResult {
        assertThat(
          jdbc.queryForList("select event_id from finops.claim_outbox_events(1, 60000)", UUID::class.java),
        ).containsExactly(events.first())
        assertThat(workerConnectionSees(events.first())["lease_token"]).isNull()
        val peer = threads.submit<List<UUID>> { worker.claim(2, 60_000).map { it.event.eventId } }
        assertThat(peer.get(10, SECONDS)).containsExactlyElementsOf(events.drop(1))
        assertThat(workerConnectionSees(events[1])["lease_token"]).isNotNull()
      }
    }
    assertThat(workerConnectionSees(events.first())["lease_token"]).isNotNull()
    assertThat(worker.claim(1, 1000)).isEmpty()
  }

  @Test
  fun `expiry permits reclaim while stale and repeated acknowledgments do not change state`() {
    val event = event(post())
    val first = worker.claim(1, 60_000).single()
    assertThat(worker.acknowledge(UUID.randomUUID(), first.token)).isEqualTo(NOT_CURRENT_CLAIM)
    val pending = event(post())
    assertThat(worker.acknowledge(pending, first.token)).isEqualTo(NOT_CURRENT_CLAIM)
    assertThat(worker.acknowledge(event, UUID.randomUUID())).isEqualTo(NOT_CURRENT_CLAIM)
    jdbc.update(
      "update finops.outbox_event set expires_at = clock_timestamp(), " +
        "next_eligible_at = now() where event_id = ?",
      event,
    )
    val expired = workerConnectionSees(event)
    assertThat(worker.acknowledge(event, first.token)).isEqualTo(NOT_CURRENT_CLAIM)
    assertThat(workerConnectionSees(event)).isEqualTo(expired)
    val reclaimed = worker.claim(1, 60_000).single()
    assertThat(reclaimed.event).isEqualTo(first.event)
    assertThat(reclaimed.token).isNotEqualTo(first.token)
    assertThat(reclaimed.expiresAt).isAfter(first.expiresAt)
    assertThat(worker.acknowledge(event, first.token)).isEqualTo(NOT_CURRENT_CLAIM)
    assertThat(worker.acknowledge(event, reclaimed.token)).isEqualTo(ACKNOWLEDGED)
    val published = workerConnectionSees(event)
    assertThat(published["published_at"]).isNotNull()
    assertThat(published["lease_token"]).isNull()
    assertThat(published["expires_at"]).isNull()
    assertThat(immutable(published)).isEqualTo(immutable(expired))
    assertThat(worker.acknowledge(event, reclaimed.token)).isEqualTo(NOT_CURRENT_CLAIM)
    assertThat(workerConnectionSees(event)).isEqualTo(published)
    assertThat(worker.claim(2, 1000).map { it.event.eventId }).containsExactly(pending)
  }

  @Test
  fun `acknowledgment reads the clock after waiting for the row lock`() {
    val claim = worker.claimFor(post())
    Executors.newSingleThreadExecutor().use { threads ->
      val waiting = checkNotNull(
        tx.execute {
          lockEvent(claim.event.eventId)
          val backend = checkNotNull(jdbc.queryForObject("select pg_backend_pid()", Int::class.java))
          val result = threads.submit<OutboxAcknowledgment> { worker.acknowledge(claim.event.eventId, claim.token) }
          awaitWaiter(backend)
          // Expire the lease while the acknowledgment is blocked on this transaction.
          jdbc.update(
            "update finops.outbox_event set expires_at = clock_timestamp(), " +
              "next_eligible_at = now() where event_id = ?",
            claim.event.eventId,
          )
          result
        },
      )
      assertThat(waiting.get(10, SECONDS)).isEqualTo(NOT_CURRENT_CLAIM)
    }
    assertThat(workerConnectionSees(claim.event.eventId)["published_at"]).isNull()
  }

  @Test
  fun `lease predicate considers an equal deadline expired`() {
    val expiry = OffsetDateTime.parse("2026-12-03T11:00:00Z")
    for ((checked, active) in listOf(
      expiry.minusNanos(1000) to true,
      expiry to false,
      expiry.plusNanos(1000) to false,
    )) {
      assertThat(
        jdbc.queryForObject("select finops.outbox_lease_active(?, ?)", Boolean::class.java, expiry, checked),
      ).isEqualTo(active)
    }
  }

  @Test
  fun `ambient transactions and commit failures leave worker state unchanged`() {
    val event = event(post())
    val before = workerConnectionSees(event)
    tx.executeWithoutResult {
      assertThatThrownBy { worker.claim(1, 60_000) }.isInstanceOf(IllegalTransactionStateException::class.java)
      assertThatThrownBy { worker.acknowledge(event, UUID.randomUUID()) }
        .isInstanceOf(IllegalTransactionStateException::class.java)
    }
    assertThat(workerConnectionSees(event)).isEqualTo(before)
    withCommitFailure { assertThatThrownBy { worker.claim(1, 60_000) }.hasStackTraceContaining("Worker commit fault") }
    assertThat(workerConnectionSees(event)).isEqualTo(before)
    val claim = worker.claim(1, 60_000).single()
    val leased = workerConnectionSees(event)
    assertThat(leased["lease_token"]).isEqualTo(claim.token)
    withCommitFailure {
      assertThatThrownBy { worker.acknowledge(event, claim.token) }.hasStackTraceContaining("Worker commit fault")
    }
    assertThat(workerConnectionSees(event)).isEqualTo(leased)
    assertThat(worker.acknowledge(event, claim.token)).isEqualTo(ACKNOWLEDGED)
    assertThat(workerConnectionSees(event)["published_at"]).isNotNull()
  }

  @Test
  fun `restricted runtime can claim and acknowledge but cannot write outbox state directly`() {
    val event = event(post())
    val role = "outbox_worker_test"
    grants(jdbc, role)
    val token = tx.execute {
      jdbc.execute("set local role $role")
      jdbc.queryForObject("select lease_token from finops.claim_outbox_events(1, 60000)", UUID::class.java)
    }
    for (sql in listOf(
      "update finops.outbox_event set published_at = now()",
      "update finops.outbox_event set event_type = 'TransferCompleted'",
      "delete from finops.outbox_event",
      "truncate finops.outbox_event",
      "insert into finops.outbox_event (published_at) values (now())",
    )) {
      assertThatThrownBy {
        tx.executeWithoutResult {
          jdbc.execute("set local role $role")
          jdbc.execute(sql)
        }
      }.hasStackTraceContaining("permission denied")
    }
    tx.executeWithoutResult {
      jdbc.execute("set local role $role")
      assertThat(
        jdbc.queryForObject("select finops.acknowledge_outbox_event(?, ?)", Boolean::class.java, event, token),
      ).isTrue()
    }
    assertPublicCannotExecute()
  }

  private fun assertPublicCannotExecute() {
    jdbc.execute("create role outbox_ungranted_test; grant usage on schema finops to outbox_ungranted_test")
    assertThatThrownBy {
      tx.executeWithoutResult {
        jdbc.execute("set local role outbox_ungranted_test")
        jdbc.execute("select finops.claim_outbox_events(1, 1000)")
      }
    }.hasStackTraceContaining("permission denied")
    assertThat(
      jdbc.queryForObject(
        "select has_function_privilege('outbox_ungranted_test', ?, 'EXECUTE')",
        Boolean::class.java,
        "finops.acknowledge_outbox_event(uuid,uuid)",
      ),
    ).isFalse()
  }

  private fun OutboxWorker.claimFor(transfer: com.finops.transfer.Transfer) =
    claim(1, 60_000).single().also { assertThat(it.event.eventId).isEqualTo(event(transfer)) }

  private fun workerConnectionSees(event: UUID) =
    observer.jdbc.queryForMap("select * from finops.outbox_event where event_id = ?", event)

  private fun immutable(row: Map<String, Any?>) =
    row - setOf("lease_token", "expires_at", "published_at", "attempt_count", "next_eligible_at", "parked_reason")

  private fun withCommitFailure(action: () -> Unit) {
    jdbc.execute(
      """
      create function finops.outbox_worker_fault() returns trigger language plpgsql as $$
      begin
        raise exception 'Worker commit fault' using errcode = '23514';
      end;
      $$;
      create constraint trigger outbox_worker_fault after update on finops.outbox_event
        deferrable initially deferred for each row execute function finops.outbox_worker_fault();
      """.trimIndent(),
    )
    try {
      action()
    } finally {
      jdbc.execute(
        "drop trigger outbox_worker_fault on finops.outbox_event; drop function finops.outbox_worker_fault()",
      )
    }
  }
}
