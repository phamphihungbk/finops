package com.finops.transfer.invariants

import java.math.BigInteger

internal const val CASH = -1
internal const val CUSTOMER_COUNT = 3
internal const val REVERSAL_DEADLINE_DAYS = 7L
internal const val POSTED = "POSTED"
internal const val REPLAYED = "REPLAYED"

internal sealed interface FinancialCommand {
  data class Fund(val customer: Int, val amount: Long, val reference: Int) : FinancialCommand
  data class Send(val source: Int, val destination: Int, val amount: Long, val reference: Int, val key: Int) :
    FinancialCommand
  data class Reverse(val original: Int, val key: Int, val elapsedDays: Long = 0, val reason: String = "Correction") :
    FinancialCommand
}

internal data class FinancialLeg(val account: Int, val direction: String, val amount: Long)

internal data class FinancialEffect(val command: FinancialCommand, val source: String, val legs: List<FinancialLeg>)

internal data class ExpectedOutcome(val name: String, val effect: FinancialEffect? = null)

internal class MixedFinancialModel {
  private val funding = mutableSetOf<Int>()
  private val transfers = mutableMapOf<Int, FinancialCommand.Send>()
  private val transferKeys = mutableMapOf<Pair<Int, Int>, FinancialCommand.Send>()
  private val reversals = mutableMapOf<Int, FinancialCommand.Reverse>()
  private val reversalKeys = mutableMapOf<Int, FinancialCommand.Reverse>()
  private val balances = ((0 until CUSTOMER_COUNT).toList() + CASH).associateWith { BigInteger.ZERO }.toMutableMap()
  val effects = mutableListOf<FinancialEffect>()

  fun balance(account: Int): BigInteger = balances.getValue(account)

  fun apply(command: FinancialCommand): ExpectedOutcome = when (command) {
    is FinancialCommand.Fund -> fund(command)
    is FinancialCommand.Send -> send(command)
    is FinancialCommand.Reverse -> reverse(command)
  }

  private fun fund(command: FinancialCommand.Fund): ExpectedOutcome = when {
    command.amount <= 0 -> ExpectedOutcome("INVALID_AMOUNT")
    !funding.add(command.reference) -> ExpectedOutcome("DUPLICATE_REFERENCE")
    else -> post(command, "SIMULATED_FUNDING", CASH, command.customer, command.amount)
  }

  private fun send(command: FinancialCommand.Send): ExpectedOutcome {
    val key = command.source to command.key
    val existing = transferKeys[key]
    return when {
      command.amount <= 0 -> ExpectedOutcome("INVALID_AMOUNT")
      command.source == command.destination -> ExpectedOutcome("SAME_ACCOUNT")
      existing == command -> ExpectedOutcome(REPLAYED, effects.single { it.command == existing })
      existing != null -> ExpectedOutcome("IDEMPOTENCY_KEY_MISMATCH")
      command.reference in transfers -> ExpectedOutcome("CONFLICTING_REFERENCE")
      balance(command.source) < command.amount.toBigInteger() -> ExpectedOutcome("INSUFFICIENT_FUNDS")
      else -> {
        transfers[command.reference] = command
        transferKeys[key] = command
        post(command, "INTERNAL_TRANSFER", command.source, command.destination, command.amount)
      }
    }
  }

  private fun reverse(command: FinancialCommand.Reverse): ExpectedOutcome {
    val original = transfers[command.original]
    val previous = reversalKeys[command.key]
    return when {
      previous?.original == command.original && previous.reason == command.reason ->
        ExpectedOutcome(REPLAYED, effects.single { it.command == previous })
      previous != null -> ExpectedOutcome("IDEMPOTENCY_KEY_MISMATCH")
      command.original in reversals -> ExpectedOutcome("ALREADY_REVERSED")
      original == null -> ExpectedOutcome("TRANSFER_NOT_FOUND")
      command.elapsedDays >= REVERSAL_DEADLINE_DAYS -> ExpectedOutcome("REVERSAL_EXPIRED")
      balance(original.destination) < original.amount.toBigInteger() -> ExpectedOutcome("INSUFFICIENT_FUNDS")
      else -> {
        reversals[command.original] = command
        reversalKeys[command.key] = command
        post(command, "TRANSFER_REVERSAL", original.destination, original.source, original.amount)
      }
    }
  }

  private fun post(command: FinancialCommand, source: String, debit: Int, credit: Int, amount: Long): ExpectedOutcome {
    val effect = FinancialEffect(
      command,
      source,
      listOf(FinancialLeg(debit, "DEBIT", amount), FinancialLeg(credit, "CREDIT", amount)),
    )
    val minor = amount.toBigInteger()
    balances[debit] = balance(debit) + if (debit == CASH) minor else -minor
    balances[credit] = balance(credit) + minor
    effects += effect
    return ExpectedOutcome(POSTED, effect)
  }
}
