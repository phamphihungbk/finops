package com.finops.transfer.invariants

import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.account.internal.AccountAction
import com.finops.account.internal.AccountService
import com.finops.ledger.FundingResult
import com.finops.ledger.LedgerService
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.Transfer
import com.finops.transfer.TransferCommand
import com.finops.transfer.TransferCreationResponse
import com.finops.transfer.TransferId
import com.finops.transfer.TransferResult
import com.finops.transfer.TransferReversalIntegrationTest.ControlledReversalClock
import com.finops.transfer.TransferService
import com.finops.transfer.internal.ReversalAdmin
import com.finops.transfer.internal.ReversalResult
import com.finops.transfer.internal.TransferReversalService
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals

internal data class ObservedEffect(
  val outcome: String,
  val id: UUID? = null,
  val transfer: Transfer? = null,
  val response: TransferCreationResponse? = null,
)

internal class InvariantHistory(
  accounts: AccountService,
  private val funding: LedgerService,
  private val transfers: TransferService,
  private val reversals: TransferReversalService,
  private val clock: ControlledReversalClock,
  private val reader: SnapshotReader,
) {
  private val owners = List(CUSTOMER_COUNT) { CustomerId(UUID.randomUUID()) }
  private val ids = owners.map {
    accounts.open(it, Currency.EUR).id.also { id -> accounts.transition(id, AccountAction.ACTIVATE) }
  }
  private val admin = ReversalAdmin("urn:finops:local", "invariant-operator")
  private val originals = mutableMapOf<Int, Transfer>()
  private val model = MixedFinancialModel()
  private val committed = mutableMapOf<FinancialCommand, UUID>()
  private val initial = reader.capture()
  private var previous = initial

  init {
    ids.forEach { assertEquals(null, initial.ledgerAccount(it.value), "Fresh customer liability") }
  }

  fun account(logical: Int): AccountId = ids[logical]

  fun identity(kind: String, index: Int): UUID =
    UUID.nameUUIDFromBytes("${ids.first().value}/$kind/$index".toByteArray(Charsets.UTF_8))

  fun step(command: FinancialCommand): String {
    val result = submit(command)
    accept(command, result)
    val state = reader.capture()
    if (result.outcome != POSTED) assertEquals(previous, state, "No committed effect for $command")
    verify(state)
    return result.outcome
  }

  fun submit(command: FinancialCommand): ObservedEffect = when (command) {
    is FinancialCommand.Fund -> when (
      val result = funding.fund(account(command.customer), money(command.amount), identity("fund", command.reference))
    ) {
      is FundingResult.Posted -> ObservedEffect(POSTED, result.journalId.value)
      FundingResult.DuplicateReference -> ObservedEffect("DUPLICATE_REFERENCE")
      FundingResult.InvalidAmount -> ObservedEffect("INVALID_AMOUNT")
      else -> error("Unexpected funding outcome: $result")
    }
    is FinancialCommand.Send -> submitTransfer(command)
    is FinancialCommand.Reverse -> submitReversal(command)
  }

  fun accept(command: FinancialCommand, actual: ObservedEffect) {
    val expected = model.apply(command)
    assertEquals(expected.name, actual.outcome, "Result for $command")
    when (expected.name) {
      POSTED -> {
        committed[command] = checkNotNull(actual.id)
        if (command is FinancialCommand.Send) originals[command.reference] = checkNotNull(actual.transfer)
      }
      REPLAYED -> assertEquals(committed.getValue(checkNotNull(expected.effect).command), actual.id, "Replay identity")
      else -> assertEquals(null, actual.id, "No receipt for a rejection")
    }
  }

  fun verify(state: InvariantSnapshot = reader.capture()) {
    state.assertHistoryPreserved(previous)
    verifyCommandModel(state)
    state.verifyRawPostings()
    previous = state
  }

  fun verifyCommandModel(state: InvariantSnapshot) {
    assertEquals(initial.journals.size + model.effects.size, state.journals.size, "One journal per effect")
    assertEquals(initial.postings.size + model.effects.size * 2, state.postings.size, "Two lines per effect")
    assertEquals(initial.transfers.size + committed.keys.count { it is FinancialCommand.Send }, state.transfers.size)
    assertEquals(initial.events.size + committed.keys.count { it is FinancialCommand.Send }, state.events.size)
    assertEquals(initial.reversals.size + committed.keys.count { it is FinancialCommand.Reverse }, state.reversals.size)
    val provisioned = model.effects.flatMap { it.legs }.map { it.account }.toSet() - CASH
    assertEquals(
      initial.accounts.size + provisioned.size,
      state.accounts.size,
      "Only committed effects provision accounts",
    )
    assertEquals(
      initial.projections.size + provisioned.size,
      state.projections.size,
      "One projection per ledger account",
    )
    model.effects.forEach { assertEffect(it, state) }
    assertModelBalances(state, provisioned)
  }

  private fun assertModelBalances(state: InvariantSnapshot, provisioned: Set<Int>) {
    ids.forEachIndexed { index, account ->
      val ledgerId = state.ledgerAccount(account.value)
      if (index in provisioned) {
        assertEquals(model.balance(index), state.projection(checkNotNull(ledgerId)), "Customer $index command balance")
      } else {
        assertEquals(null, ledgerId, "No liability for customer $index")
      }
    }
    val cash = checkNotNull(initial.ledgerAccount(null))
    assertEquals(initial.projection(cash) + model.balance(CASH), state.projection(cash), "Shared cash funding delta")
    val total = ids.mapNotNull { state.ledgerAccount(it.value) }.sumOf { state.projection(it) }
    assertEquals(model.balance(CASH), total, "Only funding changes total customer deposits")
  }

  private fun assertEffect(effect: FinancialEffect, state: InvariantSnapshot) {
    val command = effect.command
    val id = committed.getValue(command)
    val journal = when (command) {
      is FinancialCommand.Fund -> id
      is FinancialCommand.Send -> verifyTransfer(command, id, state)
      is FinancialCommand.Reverse -> verifyReversal(command, id, state)
    }
    val reference = if (command is FinancialCommand.Fund) identity("fund", command.reference) else id
    val header = state.journals.single { it.id() == journal }
    assertEquals(effect.source, header["source_type"])
    assertEquals(reference, header["business_reference"])
    val expected = effect.legs.map { leg ->
      val customer = if (leg.account == CASH) null else account(leg.account).value
      Triple(checkNotNull(state.ledgerAccount(customer)), leg.direction, leg.amount.toBigInteger())
    }
    val actual = state.postings.filter { it.id("journal_entry_id") == journal }.map {
      assertEquals("EUR", it["currency"])
      Triple(it.id("ledger_account_id"), it["direction"], it.units("amount_minor"))
    }
    assertEquals(expected.toSet(), actual.toSet(), "Exact financial effect for $command")
    assertEquals(expected.size, actual.size, "No extra posting lines for $command")
  }

  private fun verifyTransfer(command: FinancialCommand.Send, id: UUID, state: InvariantSnapshot): UUID {
    val row = state.transfers.single { it.id() == id }
    assertEquals(account(command.source).value, row["source_account_id"])
    assertEquals(account(command.destination).value, row["destination_account_id"])
    assertEquals(command.amount.toBigInteger(), row.units("amount_minor"))
    assertEquals(owners[command.source].value, row["initiated_by"])
    assertEquals(identity("reference", command.reference), row["business_reference"])
    assertEquals(identity("transfer-key", command.key), row["idempotency_key"])
    checkNotNull(row["replay_body"])
    assertEquals(originals.getValue(command.reference).journalId.value, row["journal_entry_id"])
    val event = state.events.single { it.id("transfer_id") == id }
    assertEquals(row["expected_event_id"], event["event_id"])
    assertEquals(row["completed_at"], event["occurred_at"])
    assertEquals("TransferCompleted", event["event_type"])
    assertEquals(1, (event["schema_version"] as Number).toInt())
    assertEquals(null, event["lease_token"])
    assertEquals(null, event["published_at"])
    return row.id("journal_entry_id")
  }

  private fun verifyReversal(command: FinancialCommand.Reverse, id: UUID, state: InvariantSnapshot): UUID {
    val row = state.reversals.single { it.id() == id }
    val original = originals.getValue(command.original)
    assertEquals(original.id.value, row["original_transfer_id"])
    assertEquals(identity("reversal-key", command.key), row["idempotency_key"])
    assertEquals(admin.issuer, row["admin_issuer"])
    assertEquals(admin.subject, row["admin_subject"])
    assertEquals(command.reason, row["reason"])
    val inverseJournal = row.id("journal_entry_id")
    val originalLines = state.postings.filter { it.id("journal_entry_id") == original.journalId.value }
    val inverseLines = state.postings.filter { it.id("journal_entry_id") == inverseJournal }
    val expectedLines = originalLines.map { line ->
      line + mapOf(
        "journal_entry_id" to inverseJournal,
        "direction" to if (line["direction"] == "DEBIT") "CREDIT" else "DEBIT",
      )
    }
    assertEquals(expectedLines, inverseLines, "Reversal inverts the original postings at each line number")
    return inverseJournal
  }

  private fun submitTransfer(command: FinancialCommand.Send): ObservedEffect {
    val request = TransferCommand(
      account(command.source),
      account(command.destination),
      money(command.amount),
      identity("reference", command.reference),
    )
    return when (
      val result = transfers.execute(
        owners[command.source],
        request,
        identity("transfer-key", command.key),
      )
    ) {
      is TransferResult.Completed ->
        ObservedEffect(
          if (result.replayed) REPLAYED else POSTED,
          result.transfer.id.value,
          result.transfer,
          result.response,
        )
      is TransferResult.Rejection -> ObservedEffect(result.name)
    }
  }

  private fun submitReversal(command: FinancialCommand.Reverse): ObservedEffect {
    val transfer = originals[command.original]
    val start = transfer?.completedAt ?: Instant.EPOCH
    clock.override.set(start.plus(command.elapsedDays, ChronoUnit.DAYS))
    val target = transfer?.id ?: TransferId(identity("missing-transfer", command.original))
    return when (val result = reversals.execute(admin, target, identity("reversal-key", command.key), command.reason)) {
      is ReversalResult.Completed -> ObservedEffect(if (result.replayed) REPLAYED else POSTED, result.response.id)
      is ReversalResult.Rejected -> ObservedEffect(result.name)
    }
  }

  private fun money(minor: Long): Money = Money.ofMinorUnits(minor, Currency.EUR)
}
