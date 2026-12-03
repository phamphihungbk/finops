package com.finops.outbox

import com.finops.PostgresTestConfiguration
import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.account.internal.AccountAction
import com.finops.account.internal.AccountService
import com.finops.ledger.LedgerService
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.Transfer
import com.finops.transfer.TransferCommand
import com.finops.transfer.TransferResult
import com.finops.transfer.TransferService
import com.finops.transfer.invariants.SnapshotReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(properties = ["spring.datasource.hikari.maximum-pool-size=6"])
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class)
internal abstract class OutboxFixture {
  @Autowired
  protected lateinit var jdbc: JdbcTemplate

  @Autowired
  protected lateinit var tx: TransactionTemplate

  @Autowired
  protected lateinit var transfers: TransferService

  @Autowired
  private lateinit var ledger: LedgerService

  @Autowired
  private lateinit var accounts: AccountService

  @Autowired
  private lateinit var connection: JdbcConnectionDetails

  protected val observer by lazy {
    SnapshotReader(DriverManagerDataSource(connection.jdbcUrl, connection.username, connection.password))
  }

  protected val actor = CustomerId(UUID.randomUUID())

  @BeforeEach
  fun clearEarlierPendingFixtures() {
    jdbc.update(
      """
      update finops.outbox_event set published_at = clock_timestamp(), lease_token = null, expires_at = null
      where published_at is null and parked_reason is null
      """.trimIndent(),
    )
  }

  protected fun request(): TransferCommand {
    val source = account()
    ledger.fund(source, Money.of("100", Currency.EUR), UUID.randomUUID())
    return TransferCommand(source, account(), Money.of("1", Currency.EUR), UUID.randomUUID())
  }

  protected fun post(): Transfer =
    (transfers.execute(actor, request(), UUID.randomUUID()) as TransferResult.Completed).transfer

  protected fun event(transfer: Transfer): UUID = checkNotNull(
    jdbc.queryForObject(
      "select expected_event_id from finops.transfer where id = ?",
      UUID::class.java,
      transfer.id.value,
    ),
  )

  protected fun account(): AccountId =
    accounts.open(actor, Currency.EUR).id.also { accounts.transition(it, AccountAction.ACTIVATE) }

  protected fun lockEvent(event: UUID) {
    jdbc.queryForObject(
      "select event_id from finops.outbox_event where event_id = ? for update",
      UUID::class.java,
      event,
    )
  }

  protected fun awaitWaiter(blocker: Int) {
    val deadline = System.nanoTime() + SECONDS.toNanos(8)
    while (System.nanoTime() < deadline) {
      val waiting = observer.jdbc.queryForObject(
        "select exists (select 1 from pg_stat_activity where ? = any(pg_blocking_pids(pid)))",
        Boolean::class.java,
        blocker,
      )
      if (waiting == true) return
      Thread.sleep(10)
    }
    error("No PostgreSQL worker waited on backend $blocker")
  }
}

internal fun grants(jdbc: JdbcTemplate, role: String) {
  jdbc.execute("create role $role")
  for (file in listOf("grant-ledger-runtime.sql", "grant-transfer-reversal-runtime.sql", "grant-outbox-runtime.sql")) {
    val sql = Files.readString(Path.of("scripts", file))
      .lineSequence().filterNot { it.startsWith("\\") }.joinToString("\n").replace(":\"runtime_role\"", role)
    jdbc.execute(sql)
  }
}
