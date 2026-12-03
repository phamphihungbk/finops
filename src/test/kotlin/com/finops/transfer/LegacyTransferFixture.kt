package com.finops.transfer

import com.finops.account.AccountId
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.internal.FINGERPRINT_VERSION
import com.finops.transfer.internal.fingerprint
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate

internal fun stageLegacyTransfer(jdbc: JdbcTemplate, keyed: Boolean = false) {
  val actor = UUID.randomUUID()
  val from = UUID.randomUUID()
  val to = UUID.randomUUID()
  val debit = liability(jdbc, actor, from)
  val credit = liability(jdbc, actor, to)
  val cash = UUID.fromString("00000000-0000-4000-8000-000000000001")
  journal(jdbc, UUID.randomUUID(), "SIMULATED_FUNDING", cash, debit)
  val transfer = UUID.randomUUID()
  val entry = journal(jdbc, transfer, "INTERNAL_TRANSFER", debit, credit)
  val fields = """
    id, source_account_id, destination_account_id, amount_minor, currency, initiated_by,
    business_reference, status, created_at, completed_at, journal_entry_id
  """.trimIndent()
  val values = "?, ?, ?, 30, 'EUR', ?, ?, 'COMPLETED', now(), now(), ?"
  val reference = UUID.randomUUID()
  val request = TransferCommand(AccountId(from), AccountId(to), Money.ofMinorUnits(30, Currency.EUR), reference)
  val args = arrayOf(transfer, from, to, actor, reference, entry)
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
