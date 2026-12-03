package com.finops.outbox

import com.finops.transfer.Transfer
import com.finops.transfer.TransferResult
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

internal class OutboxRecordingIntegrationTest : OutboxFixture() {
  @Test
  fun `runtime SQL must commit a reciprocal event and cannot claim its own insertion`() {
    val original = post()
    val role = "outbox_recording_test"
    grants(jdbc, role)
    val state = observer.capture()
    for (variant in mapOf(
      "missing-id" to "expected event ID",
      "missing" to "transfer_requires_outbox_event",
      "reused-id" to "transfer_expected_event_unique",
      "wrong-id" to "violates foreign key constraint",
      "wrong-transfer" to "outbox_event_matches_transfer",
      "wrong-time" to "outbox_event_matches_transfer",
      "wrong-type" to "outbox_event_event_type_check",
      "wrong-version" to "outbox_event_schema_version_check",
    ).entries) {
      assertThatThrownBy { sqlTransfer(original, role, variant.key) }.hasStackTraceContaining(variant.value)
      assertThat(observer.capture()).isEqualTo(state)
    }
    val transfer = sqlTransfer(original, role, "valid")
    assertThat(observer.capture().events).hasSize(state.events.size + 1)
    assertOrphanAndDuplicateRejected(role, transfer)
  }

  private fun assertOrphanAndDuplicateRejected(role: String, transfer: UUID) {
    val other = UUID.randomUUID()
    for (id in listOf(transfer, UUID.randomUUID())) {
      assertThatThrownBy {
        tx.executeWithoutResult {
          jdbc.execute("set local role $role")
          jdbc.update(
            """
            insert into finops.outbox_event (event_id, event_type, schema_version, transfer_id, occurred_at)
            values (?, 'TransferCompleted', 1, ?, now())
            """.trimIndent(),
            other,
            id,
          )
        }
      }.hasStackTraceContaining("outbox_event_matches_transfer")
    }
  }

  @Test
  fun `faults at append and after append roll back all earlier financial effects`() {
    val request = request()
    val key = UUID.randomUUID()
    val before = observer.capture()
    for (timing in listOf(
      "create trigger outbox_test_fault before insert on finops.outbox_event",
      "create constraint trigger outbox_test_fault after insert on finops.outbox_event deferrable initially deferred",
    )) {
      jdbc.execute(
        """
        create function finops.outbox_test_fault() returns trigger language plpgsql as $$
        begin
          raise exception 'Outbox test fault' using errcode = '23514';
        end;
        $$;
        $timing for each row execute function finops.outbox_test_fault();
        """.trimIndent(),
      )
      try {
        assertThatThrownBy { transfers.execute(actor, request, key) }.hasStackTraceContaining("Outbox test fault")
        assertThat(observer.capture()).isEqualTo(before)
      } finally {
        jdbc.execute("drop trigger outbox_test_fault on finops.outbox_event; drop function finops.outbox_test_fault()")
      }
    }
    val committed = transfers.execute(actor, request, key) as TransferResult.Completed
    val current = observer.capture()
    assertThat(current.events).hasSize(before.events.size + 1)
    assertThat(transfers.execute(actor, request, key)).isInstanceOf(TransferResult.Completed::class.java)
    assertThat(observer.capture()).isEqualTo(current)
    assertThat(current.events.single { it["transfer_id"] == committed.transfer.id.value }["event_id"])
      .isEqualTo(event(committed.transfer))
  }

  private fun sqlTransfer(original: Transfer, role: String, variant: String): UUID = checkNotNull(
    tx.execute {
      val transfer = UUID.randomUUID()
      val journal = UUID.randomUUID()
      val expected = when (variant) {
        "missing-id" -> null
        "reused-id" -> event(original)
        else -> UUID.randomUUID()
      }
      jdbc.execute("set local role $role")
      jdbc.update(
        """
        insert into finops.transfer
          (id, source_account_id, destination_account_id, amount_minor, currency, initiated_by,
           business_reference, status, created_at, completed_at, journal_entry_id, expected_event_id)
        select ?, source_account_id, destination_account_id, amount_minor, currency, initiated_by,
          ?, status, '2000-01-01', '2000-01-01', ?, ? from finops.transfer where id = ?
        """.trimIndent(),
        transfer,
        UUID.randomUUID(),
        journal,
        expected,
        original.id.value,
      )
      cloneJournal(original.journalId.value, journal, transfer)
      if (variant != "missing") insertEvent(variant, transfer, expected)
      if (variant == "valid") assertPendingBeforeCommit(transfer, checkNotNull(expected))
      transfer
    },
  )

  private fun assertPendingBeforeCommit(transfer: UUID, expected: UUID) {
    assertThat(
      jdbc.queryForList("select event_id from finops.claim_outbox_events(100, 1000)", UUID::class.java),
    ).doesNotContain(expected)
    assertThat(
      observer.jdbc.queryForList("select event_id from finops.claim_outbox_events(100, 1000)", UUID::class.java),
    ).doesNotContain(expected)
    assertThat(
      observer.jdbc.queryForObject("select count(*) from finops.transfer where id = ?", Int::class.java, transfer),
    ).isZero()
  }

  private fun insertEvent(variant: String, transfer: UUID, expected: UUID?) {
    jdbc.update(
      """
      insert into finops.outbox_event (event_id, event_type, schema_version, transfer_id, occurred_at)
      select ?, ?, ?, ?, completed_at + ? * interval '1 second' from finops.transfer where id = ?
      """.trimIndent(),
      if (variant == "wrong-id") UUID.randomUUID() else expected,
      if (variant == "wrong-type") "TransferReversed" else "TransferCompleted",
      if (variant == "wrong-version") 2 else 1,
      if (variant == "wrong-transfer") UUID.randomUUID() else transfer,
      if (variant == "wrong-time") 1 else 0,
      transfer,
    )
  }

  private fun cloneJournal(original: UUID, journal: UUID, transfer: UUID) {
    jdbc.update(
      """
      insert into finops.journal_entry (id, source_type, business_reference, currency, recorded_at, effective_at)
      values (?, 'INTERNAL_TRANSFER', ?, 'EUR', now(), now())
      """.trimIndent(),
      journal,
      transfer,
    )
    jdbc.update(
      """
      insert into finops.ledger_posting (journal_entry_id, line_number, ledger_account_id, currency, direction, amount_minor)
      select ?, line_number, ledger_account_id, currency, direction, amount_minor
      from finops.ledger_posting where journal_entry_id = ?
      """.trimIndent(),
      journal,
      original,
    )
    jdbc.update("update finops.journal_entry set sealed = true where id = ?", journal)
  }
}
