package com.finops.transfer

import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.ledger.JournalEntryId
import com.finops.shared.Currency
import com.finops.shared.Money
import java.time.Instant
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test

class TransferTest {
  private val time = Instant.parse("2026-01-01T10:00:00Z")
  private val command = TransferCommand(
    AccountId(UUID.randomUUID()),
    AccountId(UUID.randomUUID()),
    Money.of("30.00", Currency.EUR),
    UUID.randomUUID(),
  )

  @Test
  fun `a completed transfer retains its canonical command and audit data`() {
    val transfer = completed()
    assertThat(transfer.status).isEqualTo(TransferStatus.COMPLETED)
    assertThat(transfer.command).isEqualTo(command.copy(amount = Money.of("30", Currency.EUR)))
    assertThat(transfer.createdAt).isEqualTo(transfer.completedAt)
    assertThat(transfer.command.copy(reference = UUID.randomUUID())).isNotEqualTo(transfer.command)
  }

  @Test
  fun `invalid amount same account and completion before creation cannot be persisted as domain values`() {
    val invalid = listOf(
      command.copy(amount = Money.zero(Currency.EUR)),
      command.copy(amount = Money.of("-1", Currency.EUR)),
      command.copy(destination = command.source),
    )
    invalid.forEach { request -> assertThatIllegalArgumentException().isThrownBy { completed(request) } }
    assertThatIllegalArgumentException().isThrownBy { completed(at = time.minusSeconds(1)) }
  }

  private fun completed(request: TransferCommand = command, at: Instant = time): Transfer = Transfer(
    TransferId(UUID.randomUUID()),
    request,
    CustomerId(UUID.randomUUID()),
    JournalEntryId(UUID.randomUUID()),
    time,
    at,
  )
}
