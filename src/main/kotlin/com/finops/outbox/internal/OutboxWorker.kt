package com.finops.outbox.internal

import com.finops.eventdelivery.RecoveryTiming
import com.finops.outbox.OutboxEvent
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate

internal data class OutboxClaim(val event: OutboxEvent, val token: UUID, val expiresAt: Instant)

internal enum class OutboxAcknowledgment { ACKNOWLEDGED, NOT_CURRENT_CLAIM }

@Service
internal class OutboxWorker(private val jdbc: JdbcTemplate, manager: PlatformTransactionManager) {
  private val transaction = TransactionTemplate(manager).apply {
    setName("outbox-worker")
    isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
  }

  @Transactional(propagation = Propagation.NEVER)
  fun claim(batchSize: Int, leaseMillis: Int, retry: RecoveryTiming = RecoveryTiming.publication()): List<OutboxClaim> =
    committed {
      jdbc.query("select * from finops.claim_outbox_events(?, ?, ?, ?, ?)", { rs, _ ->
        OutboxClaim(
          OutboxEvent(
            rs.getObject("event_id", UUID::class.java),
            rs.getString("event_type"),
            rs.getShort("schema_version"),
            rs.getObject("transfer_id", UUID::class.java),
            rs.getObject("occurred_at", OffsetDateTime::class.java).toInstant(),
          ),
          rs.getObject("lease_token", UUID::class.java),
          rs.getObject("expires_at", OffsetDateTime::class.java).toInstant(),
        )
      }, batchSize, leaseMillis, retry.firstMillis, retry.secondMillis, retry.probeMillis)
    }

  @Transactional(propagation = Propagation.NEVER)
  fun acknowledge(eventId: UUID, token: UUID): OutboxAcknowledgment = committed {
    val accepted = checkNotNull(
      jdbc.queryForObject("select finops.acknowledge_outbox_event(?, ?)", Boolean::class.java, eventId, token),
    )
    if (accepted) OutboxAcknowledgment.ACKNOWLEDGED else OutboxAcknowledgment.NOT_CURRENT_CLAIM
  }

  @Transactional(propagation = Propagation.NEVER)
  fun park(eventId: UUID, token: UUID, reason: String): Boolean = committed {
    jdbc.queryForObject("select finops.park_outbox_event(?, ?, ?)", Boolean::class.java, eventId, token, reason) == true
  }

  private fun <T : Any> committed(action: () -> T): T = checkNotNull(
    transaction.execute { status ->
      check(status.isNewTransaction) { "A worker operation requires its own transaction" }
      action()
    },
  )
}
