package com.finops.transfer

import com.finops.account.AccountId
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.internal.FINGERPRINT_VERSION
import com.finops.transfer.internal.fingerprint
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate

internal fun stageLegacyTransfer(jdbc: JdbcTemplate, keyed: Boolean = false, withOutbox: Boolean = false): UUID {
  val actor = UUID.randomUUID()
  val from = UUID.randomUUID()
  val to = UUID.randomUUID()
  val debit = liability(jdbc, actor, from)
  val credit = liability(jdbc, actor, to)
  val cash = UUID.fromString("00000000-0000-4000-8000-000000000001")
  journal(jdbc, UUID.randomUUID(), "SIMULATED_FUNDING", cash, debit)
  val transfer = UUID.randomUUID()
  val entry = journal(jdbc, transfer, "INTERNAL_TRANSFER", debit, credit)
  val baseFields = """
    id, source_account_id, destination_account_id, amount_minor, currency, initiated_by,
    business_reference, status, created_at, completed_at, journal_entry_id
  """.trimIndent()
  val event = if (withOutbox) UUID.randomUUID() else null
  val fields = if (event != null) "$baseFields, expected_event_id" else baseFields
  val baseValues = "?, ?, ?, 30, 'EUR', ?, ?, 'COMPLETED', now(), now(), ?"
  val values = if (event != null) "$baseValues, ?" else baseValues
  val reference = UUID.randomUUID()
  val request = TransferCommand(AccountId(from), AccountId(to), Money.ofMinorUnits(30, Currency.EUR), reference)
  val args = listOfNotNull(transfer, from, to, actor, reference, entry, event).toTypedArray()
  if (keyed) {
    jdbc.update(
      """
      insert into finops.transfer ($fields, idempotency_key, fingerprint_version, request_fingerprint,
        replay_http_status, replay_location, replay_body)
      values ($values, ?, 1, ?, 201, ?, '{}'::jsonb)
      """.trimIndent(),
      *args,
      UUID.randomUUID(),
      request.fingerprint(FINGERPRINT_VERSION),
      "/api/v1/transfers/$transfer",
    )
  } else {
    jdbc.update("insert into finops.transfer ($fields) values ($values)", *args)
  }
  if (event != null) appendFixtureEvent(jdbc, event, transfer)
  return transfer
}

private fun appendFixtureEvent(jdbc: JdbcTemplate, event: UUID, transfer: UUID) {
  jdbc.update(
    """
    insert into finops.outbox_event(event_id, event_type, schema_version, transfer_id, occurred_at)
    values (?, 'TransferCompleted', 1, ?, now())
    """.trimIndent(),
    event,
    transfer,
  )
}

private fun liability(jdbc: JdbcTemplate, actor: UUID, account: UUID): UUID {
  val id = UUID.randomUUID()
  jdbc.update("insert into finops.account values (?, ?, 'EUR', 'ACTIVE', now(), now())", account, actor)
  jdbc.update(
    "insert into finops.ledger_account values (?, ?, 'LIABILITY', 'CUSTOMER_DEPOSIT', 'EUR', ?, now())",
    id,
    "CUSTOMER_DEPOSIT_$account",
    account,
  )
  return id
}

private fun journal(jdbc: JdbcTemplate, reference: UUID, source: String, debit: UUID, credit: UUID): UUID {
  val id = UUID.randomUUID()
  jdbc.update("insert into finops.journal_entry values (?, ?, ?, 'EUR', now(), now(), false)", id, source, reference)
  jdbc.update("insert into finops.ledger_posting values (?, 1, ?, 'EUR', 'DEBIT', 30)", id, debit)
  jdbc.update("insert into finops.ledger_posting values (?, 2, ?, 'EUR', 'CREDIT', 30)", id, credit)
  jdbc.update("update finops.journal_entry set sealed = true where id = ?", id)
  return id
}

internal fun stageInverse(jdbc: JdbcTemplate, original: UUID, oldEntry: UUID, id: UUID, variant: String = "") {
  val entry = UUID.randomUUID()
  if (variant != "orphan") insertReversal(jdbc, id, original, entry)
  if (variant == "no-journal") return
  jdbc.update(
    "insert into finops.journal_entry values (?, 'TRANSFER_REVERSAL', ?, 'EUR', now(), now(), false)",
    entry,
    id,
  )
  jdbc.update(
    """
    insert into finops.ledger_posting
    select ?, line_number, ledger_account_id, currency,
      case when direction = 'CREDIT' then 'DEBIT' else 'CREDIT' end,
      case when ? = 'wrong' or (? = 'extra' and direction = 'CREDIT') then 29 else amount_minor end
    from finops.ledger_posting where journal_entry_id = ? and (? <> 'missing' or line_number = 1)
    """.trimIndent(),
    entry,
    variant,
    variant,
    oldEntry,
    variant,
  )
  if (variant == "extra") {
    jdbc.update(
      """
      insert into finops.ledger_posting
      select journal_entry_id, 3, ledger_account_id, currency, direction, 1
      from finops.ledger_posting where journal_entry_id = ? and direction = 'DEBIT'
      """.trimIndent(),
      entry,
    )
  }
  jdbc.update("update finops.journal_entry set sealed = true where id = ?", entry)
}

internal fun insertReversal(jdbc: JdbcTemplate, id: UUID, original: UUID, entry: UUID) {
  jdbc.update(
    """
    insert into finops.transfer_reversal
    values (?, ?, ?, now(), 'urn:finops:test', 'operator', 'Correction', ?, 1, repeat('a',64))
    """.trimIndent(),
    id,
    original,
    entry,
    UUID.randomUUID(),
  )
}
