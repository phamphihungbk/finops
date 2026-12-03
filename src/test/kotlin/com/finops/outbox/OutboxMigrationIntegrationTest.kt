package com.finops.outbox

import com.finops.PostgresTestConfiguration
import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.TransferCommand
import com.finops.transfer.TransferResult
import com.finops.transfer.TransferService
import com.finops.transfer.stageLegacyTransfer
import java.util.UUID
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(properties = ["spring.flyway.target=7"])
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class)
internal class OutboxMigrationIntegrationTest @Autowired constructor(
  private val dataSource: DataSource,
  private val jdbc: JdbcTemplate,
  private val transactions: TransactionTemplate,
  private val transfers: TransferService,
) {
  @Test
  fun `cutover preserves keyed and unkeyed history and excludes historical transfers from the outbox`() {
    transactions.executeWithoutResult {
      stageLegacyTransfer(jdbc)
      stageLegacyTransfer(jdbc, keyed = true)
    }
    val historical = jdbc.queryForList("select * from finops.transfer order by id")
    val postings = jdbc.queryForList("select * from finops.ledger_posting order by journal_entry_id, line_number")
    Flyway.configure().dataSource(dataSource).defaultSchema("finops").target("8").load().migrate()
    val migrated = jdbc.queryForList("select * from finops.transfer order by id")
    assertThat(migrated.map { it - "expected_event_id" }).isEqualTo(historical)
    assertThat(migrated).allMatch { it["expected_event_id"] == null }
    assertThat(jdbc.queryForList("select * from finops.ledger_posting order by journal_entry_id, line_number"))
      .isEqualTo(postings)

    val keyed = historical.single { it["idempotency_key"] != null }
    val replay = transfers.execute(
      CustomerId(keyed["initiated_by"] as UUID),
      TransferCommand(
        AccountId(keyed["source_account_id"] as UUID),
        AccountId(keyed["destination_account_id"] as UUID),
        Money.ofMinorUnits(keyed["amount_minor"] as Long, Currency.EUR),
        keyed["business_reference"] as UUID,
      ),
      keyed["idempotency_key"] as UUID,
    ) as TransferResult.Completed
    assertThat(replay.replayed).isTrue()
    assertThat(replay.transfer.id.value).isEqualTo(keyed["id"])

    assertHistoricalAppendRejected(keyed["id"] as UUID)
    Flyway.configure().dataSource(dataSource).defaultSchema("finops").load().migrate()
    assertThat(jdbc.queryForList("select * from finops.transfer order by id")).isEqualTo(migrated)
    assertThat(jdbc.queryForList("select * from finops.ledger_posting order by journal_entry_id, line_number"))
      .isEqualTo(postings)
    assertThat(jdbc.queryForList("select * from finops.outbox_event")).isEmpty()
  }

  private fun assertHistoricalAppendRejected(transferId: UUID) {
    val role = "outbox_upgrade_test"
    grants(jdbc, role)
    assertThatThrownBy {
      transactions.executeWithoutResult {
        jdbc.execute("set local role $role")
        jdbc.update(
          """
          insert into finops.outbox_event (event_id, event_type, schema_version, transfer_id, occurred_at)
          select gen_random_uuid(), 'TransferCompleted', 1, id, completed_at from finops.transfer where id = ?
          """.trimIndent(),
          transferId,
        )
      }
    }.hasStackTraceContaining("outbox_event_matches_transfer")
  }
}
