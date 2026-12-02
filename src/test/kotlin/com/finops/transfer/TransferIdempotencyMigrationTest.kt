package com.finops.transfer

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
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

class TransferIdempotencyMigrationTest {
  @Test
  fun `V6 preserves V5 history and grants and rejects partial replay data`() {
    val image = DockerImageName.parse(System.getProperty("finops.postgres.image"))
    PostgreSQLContainer<Nothing>(image).use { postgres ->
      postgres.start()
      val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
      val configuration = Flyway.configure().dataSource(source).defaultSchema("finops")
      configuration.target("5").load().migrate()
      val jdbc = JdbcTemplate(source)
      jdbc.execute("create role transfer_upgrade_runtime")
      val grants = Files.readString(Path.of("scripts/grant-ledger-runtime.sql"))
        .lineSequence().filterNot { it.startsWith("\\") }.joinToString("\n")
        .replace(":\"runtime_role\"", "transfer_upgrade_runtime")
      jdbc.execute(grants)
      TransactionTemplate(DataSourceTransactionManager(source)).executeWithoutResult { stageLegacyTransfer(jdbc) }
      configuration.target("6").load().migrate()
      assertMigrated(jdbc)
    }
  }

  private fun stageLegacyTransfer(jdbc: JdbcTemplate) {
    val actor = UUID.randomUUID()
    val from = UUID.randomUUID()
    val to = UUID.randomUUID()
    val debit = liability(jdbc, actor, from)
    val credit = liability(jdbc, actor, to)
    val cash = UUID.fromString("00000000-0000-4000-8000-000000000001")
    journal(jdbc, UUID.randomUUID(), "SIMULATED_FUNDING", cash, debit)
    val transfer = UUID.randomUUID()
    val entry = journal(jdbc, transfer, "INTERNAL_TRANSFER", debit, credit)
    jdbc.update(
      """
      insert into finops.transfer values (?, ?, ?, 30, 'EUR', ?, ?, 'COMPLETED', now(), now(), ?)
      """.trimIndent(),
      transfer,
      from,
      to,
      actor,
      UUID.randomUUID(),
      entry,
    )
  }

  private fun assertMigrated(jdbc: JdbcTemplate) {
    val legacy = jdbc.queryForMap("select id, idempotency_key, replay_body from finops.transfer")
    assertThat(legacy["idempotency_key"]).isNull()
    assertThat(legacy["replay_body"]).isNull()
    assertThat(jdbc.queryForObject("select count(*) from finops.ledger_posting", Int::class.java)).isEqualTo(4)
    assertThat(
      jdbc.queryForObject(
        "select sum(booked_minor) from finops.ledger_account_balance where booked_minor > 0",
        Long::class.java,
      ),
    ).isEqualTo(60)
    for (privilege in listOf("SELECT", "INSERT")) {
      assertThat(
        jdbc.queryForObject(
          "select has_column_privilege('transfer_upgrade_runtime', 'finops.transfer', 'replay_body', ?)",
          Boolean::class.java,
          privilege,
        ),
      ).isTrue()
    }
    assertThatThrownBy { jdbc.update("update finops.transfer set idempotency_key = ?", UUID.randomUUID()) }
      .hasMessageContaining("append-only")
    assertThatThrownBy {
      jdbc.update(
        """
        insert into finops.transfer
          (id, source_account_id, destination_account_id, amount_minor, currency, initiated_by,
           business_reference, status, created_at, completed_at, journal_entry_id, idempotency_key)
        select ?, source_account_id, destination_account_id, amount_minor, currency, initiated_by,
          ?, status, created_at, completed_at, ?, ? from finops.transfer where id = ?
        """.trimIndent(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        legacy["id"],
      )
    }.hasMessageContaining("transfer_replay_record_check")
  }

  private fun liability(jdbc: JdbcTemplate, actor: UUID, account: UUID): UUID {
    val id = UUID.randomUUID()
    jdbc.update("insert into finops.account values (?, ?, 'EUR', 'ACTIVE', now(), now())", account, actor)
    jdbc.update(
      "insert into finops.ledger_account values (?, ?, 'LIABILITY', 'CUSTOMER_DEPOSIT', 'EUR', ?, now())",
      id,
      "CUSTOMER_DEPOSIT_$account",
      account,
    )
    return id
  }

  private fun journal(jdbc: JdbcTemplate, reference: UUID, source: String, debit: UUID, credit: UUID): UUID {
    val id = UUID.randomUUID()
    jdbc.update("insert into finops.journal_entry values (?, ?, ?, 'EUR', now(), now(), false)", id, source, reference)
    jdbc.update("insert into finops.ledger_posting values (?, 1, ?, 'EUR', 'DEBIT', 30)", id, debit)
    jdbc.update("insert into finops.ledger_posting values (?, 2, ?, 'EUR', 'CREDIT', 30)", id, credit)
    jdbc.update("update finops.journal_entry set sealed = true where id = ?", id)
    return id
  }
}
