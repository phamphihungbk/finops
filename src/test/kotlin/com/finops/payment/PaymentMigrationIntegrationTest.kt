package com.finops.payment

import com.finops.PostgresTestConfiguration
import com.finops.transfer.invariants.SnapshotReader
import com.finops.transfer.stageLegacyTransfer
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(properties = ["spring.flyway.target=12"])
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class)
internal class PaymentMigrationIntegrationTest @Autowired constructor(
  private val dataSource: DataSource,
  private val jdbc: JdbcTemplate,
  private val transactions: TransactionTemplate,
) {
  @Test
  fun `migration creates an empty payment slice and preserves an existing transfer and outbox event`() {
    transactions.executeWithoutResult { stageLegacyTransfer(jdbc, withOutbox = true) }
    val financial = SnapshotReader(dataSource)
    val before = financial.capture()
    val accountRows = jdbc.queryForList("select * from finops.account order by id")
    val eventRows = jdbc.queryForList("select * from finops.outbox_event order by event_id")
    assertThat(eventRows).hasSize(1)
    Flyway.configure().dataSource(dataSource).defaultSchema("finops").target("13").load().migrate()
    assertThat(jdbc.queryForList("select * from finops.payment")).isEmpty()
    assertThat(financial.capture()).isEqualTo(before)
    assertThat(jdbc.queryForList("select * from finops.account order by id")).isEqualTo(accountRows)
    assertThat(jdbc.queryForList("select * from finops.outbox_event order by event_id")).isEqualTo(eventRows)
  }
}
