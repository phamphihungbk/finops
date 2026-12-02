package com.finops.ledger.internal

import java.util.UUID
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

class BalanceMigrationIntegrationTest {
  @Test
  fun `V4 backfills existing sealed history and zero accounts and initializes newly provisioned rows`() {
    withV3 { source, jdbc ->
      val liability = provision(jdbc)
      val empty = provision(jdbc)
      postV3(source, jdbc, liability, listOf(10_000, 3_000))
      flyway(source).migrate()
      assertThat(booked(jdbc, cash)).isEqualTo(13_000L)
      assertThat(booked(jdbc, liability)).isEqualTo(13_000L)
      assertThat(booked(jdbc, empty)).isZero()
      assertThat(booked(jdbc, provision(jdbc))).isZero()
    }
  }

  @Test
  fun `V4 rejects preexisting wide balances atomically and preserves sealed history`() {
    withV3 { source, jdbc ->
      val liability = provision(jdbc)
      postV3(source, jdbc, liability, listOf(Long.MAX_VALUE, 1))
      assertThatThrownBy { flyway(source).migrate() }.hasStackTraceContaining("Booked balance exceeds the Money range")
      assertThat(
        jdbc.queryForObject("select to_regclass('finops.ledger_account_balance') is null", Boolean::class.java),
      )
        .isTrue()
      assertThat(jdbc.queryForObject("select count(*) from finops.journal_entry where sealed", Int::class.java))
        .isEqualTo(1)
      assertThat(jdbc.queryForObject("select count(*) from finops.ledger_posting", Int::class.java)).isEqualTo(4)
    }
  }

  private val cash = UUID.fromString("00000000-0000-4000-8000-000000000001")

  private fun withV3(run: (DataSource, JdbcTemplate) -> Unit) {
    val image = DockerImageName.parse(System.getProperty("finops.postgres.image"))
    PostgreSQLContainer<Nothing>(image).use { postgres ->
      postgres.start()
      val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
      Flyway.configure().dataSource(source).defaultSchema("finops").target("3").load().migrate()
      run(source, JdbcTemplate(source))
    }
  }

  private fun flyway(source: DataSource) = Flyway.configure().dataSource(source).defaultSchema("finops").load()

  private fun provision(jdbc: JdbcTemplate): UUID {
    val id = UUID.randomUUID()
    val ledger = UUID.randomUUID()
    jdbc.update("insert into finops.account values (?, ?, 'EUR', 'ACTIVE', now(), now())", id, id)
    jdbc.update(
      "insert into finops.ledger_account values (?, ?, 'LIABILITY', 'CUSTOMER_DEPOSIT', 'EUR', ?, now())",
      ledger,
      "CUSTOMER_DEPOSIT_$id",
      id,
    )
    return ledger
  }

  private fun postV3(source: DataSource, jdbc: JdbcTemplate, liability: UUID, amounts: List<Long>) {
    TransactionTemplate(DataSourceTransactionManager(source)).executeWithoutResult {
      val entry = UUID.randomUUID()
      jdbc.update(
        "insert into finops.journal_entry values (?, 'SIMULATED_FUNDING', ?, 'EUR', now(), now(), false)",
        entry,
        UUID.randomUUID(),
      )
      amounts.forEachIndexed { index, amount ->
        jdbc.update(
          "insert into finops.ledger_posting values (?, ?, ?, 'EUR', 'DEBIT', ?)",
          entry,
          2 * index + 1,
          cash,
          amount,
        )
        jdbc.update(
          "insert into finops.ledger_posting values (?, ?, ?, 'EUR', 'CREDIT', ?)",
          entry,
          2 * index + 2,
          liability,
          amount,
        )
      }
      jdbc.update("update finops.journal_entry set sealed = true where id = ?", entry)
    }
  }

  private fun booked(jdbc: JdbcTemplate, id: UUID) = jdbc.queryForObject(
    "select booked_minor from finops.ledger_account_balance where ledger_account_id = ?",
    Long::class.javaObjectType,
    id,
  )
}
