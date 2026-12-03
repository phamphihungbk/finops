package com.finops.outbox

import com.finops.outbox.internal.OutboxAcknowledgment.NOT_CURRENT_CLAIM
import com.finops.outbox.internal.OutboxWorker
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

internal class OutboxRecoveryIntegrationTest : OutboxFixture() {
  @Autowired
  private lateinit var worker: OutboxWorker

  @Autowired
  private lateinit var connection: JdbcConnectionDetails

  @Test
  fun `abandoned claims persist attempts and the two eligibility deadlines independently`() {
    val id = event(post())
    val original = worker.claim(1, 2000).single()
    assertThat(attempts(id)).isEqualTo(1)
    jdbc.update("update finops.outbox_event set expires_at = clock_timestamp() where event_id = ?", id)
    assertThat(worker.claim(1, 2000)).isEmpty()
    jdbc.update(
      "update finops.outbox_event set expires_at = now() + interval '1 minute', " +
        "next_eligible_at = now() where event_id = ?",
      id,
    )
    assertThat(worker.claim(1, 2000)).isEmpty()
    jdbc.update("update finops.outbox_event set expires_at = clock_timestamp() where event_id = ?", id)
    val recovered = worker.claim(1, 2000).single()
    assertThat(recovered.token).isNotEqualTo(original.token)
    assertThat(recovered.event).isEqualTo(original.event)
    assertThat(attempts(id)).isEqualTo(2)
    assertThat(worker.park(id, original.token, "RECORD_TOO_LARGE")).isFalse()
    assertThat(worker.acknowledge(id, original.token)).isEqualTo(NOT_CURRENT_CLAIM)
  }

  @Test
  fun `authenticated release audits the prior burst and returns the original event to claims`() {
    val id = event(post())
    val original = worker.claim(1, 60_000).single()
    assertThat(worker.park(id, original.token, "RECORD_TOO_LARGE")).isTrue()
    assertThat(worker.acknowledge(id, original.token)).isEqualTo(NOT_CURRENT_CLAIM)
    assertThat(worker.claim(1, 2000)).isEmpty()
    createReleaseOperator()
    releaseConcurrently(id)
    assertThat(attempts(id)).isZero()
    assertThat(worker.claim(1, 2000)).isEmpty()
    jdbc.update("update finops.outbox_event set next_eligible_at = now() where event_id = ?", id)
    assertThat(worker.claim(1, 2000).single().event).isEqualTo(original.event)
    assertThat(attempts(id)).isEqualTo(1)
    assertThat(jdbc.queryForMap("select * from finops.outbox_release_audit where event_id = ?", id))
      .containsEntry("actor", "release_test").containsEntry("prior_attempt_count", 1L)
      .containsEntry("prior_parked_reason", "RECORD_TOO_LARGE")
  }

  private fun releaseConcurrently(id: UUID) {
    operatorSession().use { session ->
      session.autoCommit = false
      val cli = JdbcTemplate(SingleConnectionDataSource(session, true))
      val backend = checkNotNull(cli.queryForObject("select pg_backend_pid()", Int::class.java))
      assertThat(release(cli, id)).isTrue()
      session.rollback()
      assertThat(attempts(id)).isEqualTo(1)
      assertThat(
        jdbc.queryForObject(
          "select count(*) from finops.outbox_release_audit where event_id=?",
          Int::class.java,
          id,
        ),
      ).isZero()
      assertThat(release(cli, id)).isTrue()
      Executors.newSingleThreadExecutor().use { executor ->
        val competing = executor.submit<Boolean> {
          operatorSession().use { next -> release(JdbcTemplate(SingleConnectionDataSource(next, true)), id) == true }
        }
        try {
          awaitWaiter(backend)
          session.commit()
          assertThat(competing.get(10, SECONDS)).isFalse()
        } finally {
          session.rollback()
        }
      }
      assertThatThrownBy { cli.execute("select finops_delivery.begin_replay(1,'unauthorized')") }
        .hasStackTraceContaining("permission denied")
    }
  }

  private fun operatorSession() = DriverManager.getConnection(connection.jdbcUrl, "release_test", "release-test")

  private fun release(operator: JdbcTemplate, id: UUID) = operator.queryForObject(
    "select finops.release_outbox_event(?, 'corrected')",
    Boolean::class.java,
    id,
  )

  private fun createReleaseOperator() {
    jdbc.execute(
      """
      create role release_test login password 'release-test';
      grant usage on schema finops, finops_delivery to release_test;
      grant execute on function finops.release_outbox_event(uuid,text) to release_test;
      """.trimIndent(),
    )
  }

  private fun attempts(event: UUID) =
    jdbc.queryForObject("select attempt_count from finops.outbox_event where event_id = ?", Long::class.java, event)
}
