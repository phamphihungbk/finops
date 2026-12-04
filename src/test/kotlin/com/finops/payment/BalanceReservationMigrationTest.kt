package com.finops.payment

import com.finops.PostgresTestConfiguration
import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.ledger.internal.LedgerBalanceQuery
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.shared.sqlState
import com.finops.transfer.invariants.SnapshotReader
import com.finops.transfer.stageInverse
import com.finops.transfer.stageLegacyTransfer
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(properties = ["spring.flyway.target=13"])
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class)
internal class BalanceReservationMigrationTest @Autowired constructor(
  private val dataSource: DataSource,
  private val jdbc: JdbcTemplate,
  private val transactions: TransactionTemplate,
  private val payments: PaymentService,
  private val balances: LedgerBalanceQuery,
) {
  @Test
  fun `BR-28 V14 preserves pre-cutover history and existing intents and grants hold-aware operations`() {
    val payment = stageV13Data()
    val role = "reservation_upgrade_test"
    jdbc.execute("create role $role")
    applyGrant(role, "grant-ledger-runtime.sql")
    applyGrant(role, "grant-payment-runtime.sql")
    val intent = jdbc.queryForMap("select * from finops.payment where id = ?", payment.id.value)
    val financial = SnapshotReader(dataSource)
    val before = financial.capture()
    assertThat(before.events).hasSize(1)
    assertThat(before.reversals).hasSize(1)
    Flyway.configure().dataSource(dataSource).defaultSchema("finops").target("14").load().migrate()
    assertThat(jdbc.queryForMap("select * from finops.payment where id = ?", payment.id.value)).isEqualTo(intent)
    assertThat(financial.capture()).isEqualTo(before)
    assertThat(jdbc.queryForList("select * from finops.ledger_hold")).isEmpty()

    assertThat(catchThrowable { reserveAs(role, payment) }?.sqlState()).isEqualTo("42501")
    assertThat(jdbc.queryForList("select * from finops.ledger_hold")).isEmpty()
    val empty = checkNotNull(balances.findOwned(payment.sourceAccount, payment.initiatingCustomer))
    assertThat(empty.available).isEqualTo(empty.booked)

    applyGrant(role, "grant-balance-reservations-runtime.sql")
    assertThat(reserveAs(role, payment)).isEqualTo("RESERVED")
    assertUpgradedBalance(role, payment)
    assertThat(financial.capture()).isEqualTo(before)
  }

  private fun assertUpgradedBalance(role: String, payment: PaymentIntent) {
    val held = checkNotNull(
      transactions.execute {
        jdbc.execute("set local role $role")
        balances.findOwned(payment.sourceAccount, payment.initiatingCustomer)
      },
    )
    assertThat(held.booked.minorUnits).isEqualTo(30)
    assertThat(held.available.minorUnits).isEqualTo(10)
  }

  private fun stageV13Data(): PaymentIntent {
    val original = checkNotNull(transactions.execute { stageLegacyTransfer(jdbc, keyed = true, withOutbox = true) })
    val transfer = jdbc.queryForMap("select * from finops.transfer where id = ?", original)
    val owner = CustomerId(transfer.getValue("initiated_by") as UUID)
    val account = AccountId(transfer.getValue("source_account_id") as UUID)
    transactions.executeWithoutResult {
      stageInverse(jdbc, original, transfer.getValue("journal_entry_id") as UUID, UUID.randomUUID())
    }
    return (
      payments.create(
        owner,
        account,
        "fixture",
        Money.ofMinorUnits(20, Currency.EUR),
      ) as PaymentCreation.Created
      ).payment
  }

  private fun reserveAs(role: String, payment: PaymentIntent): String? = transactions.execute {
    jdbc.execute("set local role $role")
    jdbc.queryForObject(
      "select finops.change_balance_reservation(?, ?, 0, 'RESERVE')",
      String::class.java,
      payment.id.value,
      payment.initiatingCustomer.value,
    )
  }

  private fun applyGrant(role: String, file: String) {
    val grants = Files.readString(Path.of("scripts", file))
      .lineSequence().filterNot { it.startsWith("\\") }.joinToString("\n").replace(":\"runtime_role\"", role)
    jdbc.execute(grants)
  }
}
