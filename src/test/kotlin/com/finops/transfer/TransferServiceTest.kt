package com.finops.transfer

import com.finops.account.AccountEligibility
import com.finops.account.AccountId
import com.finops.account.AccountOwnership
import com.finops.account.CustomerId
import com.finops.ledger.LedgerTransfers
import com.finops.outbox.OutboxAppender
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.TransferResult.Rejection
import com.finops.transfer.internal.PostgresTransferRepository
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.transaction.PlatformTransactionManager

class TransferServiceTest {
  @Test
  fun `structurally invalid commands never open a transaction or access other modules`() {
    val accounts = mock(AccountEligibility::class.java)
    val ledger = mock(LedgerTransfers::class.java)
    val transfers = mock(PostgresTransferRepository::class.java)
    val manager = mock(PlatformTransactionManager::class.java)
    val ownership = mock(AccountOwnership::class.java)
    val outbox = mock(OutboxAppender::class.java)
    val service = TransferService(accounts, ledger, transfers, manager, ownership, outbox)
    val actor = CustomerId(UUID.randomUUID())
    val source = AccountId(UUID.randomUUID())
    val destination = AccountId(UUID.randomUUID())
    val request = TransferCommand(source, destination, Money.of("1", Currency.EUR), UUID.randomUUID())

    assertThat(
      service.execute(actor, request.copy(amount = Money.zero(Currency.EUR)), UUID.randomUUID()),
    ).isEqualTo(Rejection.INVALID_AMOUNT)
    assertThat(
      service.execute(actor, request.copy(destination = source), UUID.randomUUID()),
    ).isEqualTo(Rejection.SAME_ACCOUNT)
    verifyNoInteractions(accounts, ledger, transfers, manager, ownership, outbox)
  }
}
