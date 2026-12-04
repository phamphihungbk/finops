package com.finops.payment

import com.finops.PostgresTestConfiguration
import com.finops.account.CustomerId
import com.finops.account.internal.AccountAction
import com.finops.account.internal.AccountService
import com.finops.ledger.LedgerService
import com.finops.ledger.ReservationResult
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.invariants.SnapshotReader
import java.util.UUID
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles

@SpringBootTest(properties = ["spring.flyway.target=14"])
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class)
internal class ProviderMigrationTest @Autowired constructor(
  private val source: DataSource,
  private val jdbc: JdbcTemplate,
  private val accounts: AccountService,
  private val ledger: LedgerService,
  private val payments: PaymentService,
) {
  @Test
  fun `V15 preserves ordinary pre-existing V14 payment reservation and financial rows`() {
    val owner = CustomerId(UUID.randomUUID())
    val account = accounts.open(owner, Currency.EUR).id
    accounts.transition(account, AccountAction.ACTIVATE)
    val money = Money.ofMinorUnits(100, Currency.EUR)
    ledger.fund(account, money, UUID.randomUUID())
    val intent = (payments.create(owner, account, "opaque", money) as PaymentCreation.Created).payment
    assertThat(payments.reserve(owner, intent.id, 0)).isInstanceOf(ReservationResult.Reserved::class.java)
    val before = jdbc.queryForMap("select * from finops.payment where id = ?", intent.id.value)
    val holds = jdbc.queryForList("select * from finops.ledger_hold")
    val financial = SnapshotReader(source)
    val history = financial.capture()
    Flyway.configure().dataSource(source).defaultSchema("finops").target("15").load().migrate()
    val after = jdbc.queryForMap("select * from finops.payment where id = ?", intent.id.value)
    assertThat(after.filterKeys { it in before }).isEqualTo(before)
    assertThat(after).containsEntry("submission_attempt", 0L)
    assertThat(after["simulator_instance_id"]).isNull()
    assertThat(jdbc.queryForList("select * from finops.ledger_hold")).isEqualTo(holds)
    assertThat(financial.capture()).isEqualTo(history)
  }
}
