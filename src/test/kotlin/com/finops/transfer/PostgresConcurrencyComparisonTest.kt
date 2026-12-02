package com.finops.transfer

import com.finops.PostgresTestConfiguration
import com.finops.transfer.internal.sqlState
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class)
internal class PostgresConcurrencyComparisonTest @Autowired constructor(
  private val manager: PlatformTransactionManager,
  private val jdbc: JdbcTemplate,
) {
  @ParameterizedTest
  @EnumSource(Strategy::class)
  fun `two concurrent debits exhibit the selected strategy semantics`(strategy: Strategy) {
    jdbc.execute(
      "create table finops.test_concurrent_counter (amount int not null check (amount >= 0), version int not null)",
    )
    try {
      jdbc.update("insert into finops.test_concurrent_counter values (2, 0)")
      val outcomes = Executors.newFixedThreadPool(2).use { workers ->
        val barrier = CyclicBarrier(2)
        List(2) { workers.submit<String> { debit(strategy, barrier) } }.map { it.get(10, TimeUnit.SECONDS) }
      }
      assertThat(outcomes).containsExactlyInAnyOrder("applied", strategy.secondOutcome)
      assertThat(readCounter().amount).isEqualTo(strategy.finalAmount)
    } finally {
      jdbc.execute("drop table finops.test_concurrent_counter")
    }
  }

  private fun debit(strategy: Strategy, barrier: CyclicBarrier): String {
    val transaction = TransactionTemplate(manager).apply { isolationLevel = strategy.isolation }
    return try {
      checkNotNull(
        transaction.execute {
          val stale = readCounter()
          barrier.await(5, TimeUnit.SECONDS)
          if (strategy.update(stale) == 1) "applied" else "conflict"
        },
      )
    } catch (failure: RuntimeException) {
      failure.sqlState() ?: throw failure
    }
  }

  private fun Strategy.update(stale: Counter): Int = when (this) {
    Strategy.OPTIMISTIC -> jdbc.update(
      "update finops.test_concurrent_counter set amount = ?, version = version + 1 where version = ?",
      stale.amount - 1,
      stale.version,
    )
    Strategy.CONDITIONAL -> jdbc.update(
      "update finops.test_concurrent_counter set amount = amount - 1 where amount >= 1",
    )
    Strategy.PESSIMISTIC -> jdbc.update(
      "update finops.test_concurrent_counter set amount = ?",
      readCounter("for update").amount - 1,
    )
    else -> jdbc.update("update finops.test_concurrent_counter set amount = ?", stale.amount - 1)
  }

  private fun readCounter(lock: String = ""): Counter = jdbc.query(
    "select amount, version from finops.test_concurrent_counter $lock",
  ) { row, _ -> Counter(row.getInt("amount"), row.getInt("version")) }.single()

  private data class Counter(val amount: Int, val version: Int)

  enum class Strategy(
    val finalAmount: Int,
    val secondOutcome: String,
    val isolation: Int = TransactionDefinition.ISOLATION_READ_COMMITTED,
  ) {
    STALE_WRITE(1, "applied"),
    PESSIMISTIC(0, "applied"),
    OPTIMISTIC(1, "conflict"),
    CONDITIONAL(0, "applied"),
    REPEATABLE_READ(1, "40001", TransactionDefinition.ISOLATION_REPEATABLE_READ),
    SERIALIZABLE(1, "40001", TransactionDefinition.ISOLATION_SERIALIZABLE),
  }
}
