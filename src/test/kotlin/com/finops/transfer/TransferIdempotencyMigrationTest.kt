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

  @Test
  fun `V7 preserves keyed history and enforces exact reciprocal journal links under runtime grants`() {
    val image = DockerImageName.parse(System.getProperty("finops.postgres.image"))
    PostgreSQLContainer<Nothing>(image).use { postgres ->
      postgres.start()
      val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
      val configuration = Flyway.configure().dataSource(source).defaultSchema("finops")
      configuration.target("6").load().migrate()
      val jdbc = JdbcTemplate(source)
      val transaction = TransactionTemplate(DataSourceTransactionManager(source))
      transaction.executeWithoutResult { stageLegacyTransfer(jdbc, keyed = true) }
      val saved = jdbc.queryForMap("select * from finops.transfer")
      configuration.target("7").load().migrate()
      assertThat(jdbc.queryForMap("select * from finops.transfer")).isEqualTo(saved)
      val role = "transfer_reversal_runtime"
      jdbc.execute("create role $role")
      listOf("grant-ledger-runtime.sql", "grant-transfer-reversal-runtime.sql").forEach { file ->
        val grants = Files.readString(Path.of("scripts", file))
          .lineSequence().filterNot { it.startsWith("\\") }.joinToString("\n").replace(":\"runtime_role\"", role)
        jdbc.execute(grants)
      }
      val original = saved["id"] as UUID
      val oldEntry = saved["journal_entry_id"] as UUID
      assertRejectedJournals(jdbc, transaction, role, original, oldEntry)
      val reversal = UUID.randomUUID()
      transaction.executeWithoutResult {
        jdbc.execute("set local role $role")
        stageInverse(jdbc, original, oldEntry, reversal)
      }
      assertReversalGuards(jdbc, transaction, role, original, reversal)
    }
  }

  private fun assertRejectedJournals(
    jdbc: JdbcTemplate,
    transaction: TransactionTemplate,
    role: String,
    original: UUID,
    oldEntry: UUID,
  ) {
    for (variant in listOf("orphan", "missing", "extra", "wrong", "no-journal")) {
      assertThatThrownBy {
        transaction.executeWithoutResult {
          jdbc.execute("set local role $role")
          stageInverse(jdbc, original, oldEntry, UUID.randomUUID(), variant)
        }
      }.hasStackTraceContaining(
        when (variant) {
          "missing" -> "missing or unbalanced sides"
          "no-journal" -> "violates foreign key constraint"
          else -> "exact inverse"
        },
      )
    }
    assertThat(jdbc.queryForObject("select count(*) from finops.transfer_reversal", Int::class.java)).isZero()
    assertThat(jdbc.queryForObject("select count(*) from finops.ledger_posting", Int::class.java)).isEqualTo(4)
  }

  private fun assertReversalGuards(
    jdbc: JdbcTemplate,
    transaction: TransactionTemplate,
    role: String,
    original: UUID,
    reversal: UUID,
  ) {
    assertThatThrownBy {
      transaction.executeWithoutResult {
        jdbc.execute("set local role $role")
        insertReversal(jdbc, UUID.randomUUID(), original, UUID.randomUUID())
      }
    }.hasStackTraceContaining("duplicate key")
    for (sql in listOf(
      "update finops.transfer_reversal set reason = 'other'",
      "delete from finops.transfer_reversal",
    )) {
      assertThatThrownBy {
        transaction.executeWithoutResult {
          jdbc.execute("set local role $role")
          jdbc.execute(sql)
        }
      }.hasStackTraceContaining("permission denied")
      assertThatThrownBy { jdbc.execute(sql) }.hasStackTraceContaining("append-only")
    }
    assertThatThrownBy { jdbc.execute("truncate finops.transfer_reversal") }.hasStackTraceContaining("append-only")
    assertThat(jdbc.queryForObject("select id from finops.transfer_reversal", UUID::class.java)).isEqualTo(reversal)
    assertThat(jdbc.queryForObject("select count(*) from finops.ledger_posting", Int::class.java)).isEqualTo(6)
  }

  private fun stageInverse(jdbc: JdbcTemplate, original: UUID, oldEntry: UUID, id: UUID, variant: String = "") {
    val entry = UUID.randomUUID()
    if (variant != "orphan") insertReversal(jdbc, id, original, entry)
    if (variant == "no-journal") return
    jdbc.update(
      "insert into finops.journal_entry values (?, 'TRANSFER_REVERSAL', ?, 'EUR', now(), now(), false)",
      entry,
      id,
    )
    jdbc.update(
      """
      insert into finops.ledger_posting
      select ?, line_number, ledger_account_id, currency,
        case when direction = 'CREDIT' then 'DEBIT' else 'CREDIT' end,
        case when ? = 'wrong' or (? = 'extra' and direction = 'CREDIT') then 29 else amount_minor end
      from finops.ledger_posting where journal_entry_id = ? and (? <> 'missing' or line_number = 1)
      """.trimIndent(),
      entry,
      variant,
      variant,
      oldEntry,
      variant,
    )
    if (variant == "extra") {
      jdbc.update(
        """
        insert into finops.ledger_posting
        select journal_entry_id, 3, ledger_account_id, currency, direction, 1
        from finops.ledger_posting where journal_entry_id = ? and direction = 'DEBIT'
        """.trimIndent(),
        entry,
      )
    }
    jdbc.update("update finops.journal_entry set sealed = true where id = ?", entry)
  }

  private fun insertReversal(jdbc: JdbcTemplate, id: UUID, original: UUID, entry: UUID) {
    jdbc.update(
      """
      insert into finops.transfer_reversal
      values (?, ?, ?, now(), 'urn:finops:test', 'operator', 'Correction', ?, 1, repeat('a',64))
      """.trimIndent(),
      id,
      original,
      entry,
      UUID.randomUUID(),
    )
  }

  private fun stageLegacyTransfer(jdbc: JdbcTemplate, keyed: Boolean = false) {
    val actor = UUID.randomUUID()
    val from = UUID.randomUUID()
    val to = UUID.randomUUID()
    val debit = liability(jdbc, actor, from)
    val credit = liability(jdbc, actor, to)
    val cash = UUID.fromString("00000000-0000-4000-8000-000000000001")
    journal(jdbc, UUID.randomUUID(), "SIMULATED_FUNDING", cash, debit)
    val transfer = UUID.randomUUID()
    val entry = journal(jdbc, transfer, "INTERNAL_TRANSFER", debit, credit)
    val fields = """
      id, source_account_id, destination_account_id, amount_minor, currency, initiated_by,
      business_reference, status, created_at, completed_at, journal_entry_id
    """.trimIndent()
    val values = "?, ?, ?, 30, 'EUR', ?, ?, 'COMPLETED', now(), now(), ?"
    val args = arrayOf(transfer, from, to, actor, UUID.randomUUID(), entry)
    if (keyed) {
      jdbc.update(
        """
        insert into finops.transfer ($fields, idempotency_key, fingerprint_version, request_fingerprint,
          replay_http_status, replay_location, replay_body)
        values ($values, ?, 1, repeat('a',64), 201, ?, '{}'::jsonb)
        """.trimIndent(),
        *args,
        UUID.randomUUID(),
        "/api/v1/transfers/$transfer",
      )
    } else {
      jdbc.update("insert into finops.transfer ($fields) values ($values)", *args)
    }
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
