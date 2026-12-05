package com.finops

import com.finops.account.AccountId
import com.finops.ledger.FundingResult
import com.finops.ledger.LedgerService
import com.finops.shared.Currency
import com.finops.shared.Money
import java.util.UUID
import org.flywaydb.core.Flyway
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder

private const val FUND_COMMAND_SIZE = 3

internal fun runKindJob(args: List<String>) {
  check(System.getenv("SPRING_PROFILES_ACTIVE") == "kind") { "Kind jobs require the Kind profile" }
  when (args.firstOrNull()) {
    "migrate" -> {
      require(args.size == 1)
      Flyway.configure()
        .dataSource(requiredEnv("FINOPS_DB_URL"), requiredEnv("FINOPS_DB_USER"), requiredEnv("FINOPS_DB_PASSWORD"))
        .defaultSchema("finops")
        // A retained database can outlive the app release. Reject a JAR missing any applied migration.
        .configuration(mapOf("flyway.ignoreMigrationPatterns" to ""))
        .load()
        .migrate()
    }
    "fund" -> {
      require(args.size == FUND_COMMAND_SIZE)
      val account = AccountId(UUID.fromString(args[1]))
      val reference = UUID.fromString(args[2])
      SpringApplicationBuilder(FinOpsApplication::class.java).web(WebApplicationType.NONE).run().use { context ->
        val ledger = context.getBean(LedgerService::class.java)
        val result = ledger.fund(account, Money.of("100.00", Currency.EUR), reference)
        check(result is FundingResult.Posted) { "Synthetic funding failed: ${result.javaClass.simpleName}" }
        println("Synthetic funding journal: ${result.journalId.value}")
      }
    }
    else -> error("Unknown Kind job")
  }
}

private fun requiredEnv(name: String): String = requireNotNull(System.getenv(name)) { "$name is required" }
