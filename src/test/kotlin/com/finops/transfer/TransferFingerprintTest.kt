package com.finops.transfer

import com.finops.account.AccountId
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.internal.FINGERPRINT_VERSION
import com.finops.transfer.internal.fingerprint
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class TransferFingerprintTest {
  @Test
  fun `version one encodes exact money and includes every identity field`() {
    val source = AccountId(UUID(0, 1))
    val destination = AccountId(UUID(0, 2))
    val command = TransferCommand(source, destination, Money.of("10.00", Currency.EUR), UUID(0, 3))
    val hash = command.fingerprint(FINGERPRINT_VERSION)
    assertThat(hash).isEqualTo("59bc9f6c088e0de51c34849e62f3649e10c26f63348b18c0381a1be86e54ac4e")
    assertThat(command.copy(amount = Money.of("10.0", Currency.EUR)).fingerprint(FINGERPRINT_VERSION)).isEqualTo(hash)
    val changed = listOf(
      command.copy(source = AccountId(UUID(0, 4))),
      command.copy(destination = AccountId(UUID(0, 4))),
      command.copy(amount = Money.of("10.01", Currency.EUR)),
      command.copy(amount = Money.of("1000", Currency.JPY)),
      command.copy(reference = UUID(0, 4)),
    )
    assertThat(changed.map { it.fingerprint(FINGERPRINT_VERSION) }).doesNotContain(hash).doesNotHaveDuplicates()
  }
}
