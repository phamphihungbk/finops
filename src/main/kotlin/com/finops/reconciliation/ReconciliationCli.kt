package com.finops.reconciliation

import com.finops.payment.ExportLimits
import com.finops.payment.ExportWindow
import com.finops.payment.PaymentExportClient
import com.finops.payment.exportLimitsFrom
import com.finops.reconciliation.internal.Reconciliation
import com.finops.reconciliation.internal.ReconciliationStore
import com.finops.reconciliation.internal.attestOriginal
import java.net.URI
import java.sql.DriverManager
import java.time.Instant
import java.util.Properties
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

private const val START_ARGS = 4
private const val DISPOSITION_ARGS = 8
private const val REQUEUE_ARGS = 6

fun runReconciliationCli(args: List<String>, environment: Map<String, String> = System.getenv()) {
  operatorDb(environment, "FINOPS_RECONCILIATION").use { connection ->
    val jdbc = JdbcTemplate(SingleConnectionDataSource(connection, true))
    when (args.firstOrNull()) {
      "start", "resume", "replay" -> executeRun(args, environment, ReconciliationStore(jdbc))
      "inspect" -> inspect(args, jdbc)
      "disposition" -> disposition(args, jdbc)
      "requeue" -> requeue(args, jdbc, environment)
      else -> error("Use start, resume, replay, inspect, disposition, or requeue")
    }
  }
}

private fun executeRun(args: List<String>, environment: Map<String, String>, store: ReconciliationStore) {
  val limits = exportLimitsFrom(environment)
  val reconciliation = Reconciliation(store, limits, exportClient(args.first(), environment, limits))
  when (args.first()) {
    "start" -> {
      require(args.size == START_ARGS)
      val (instance, start, end) = args.drop(1)
      val window = ExportWindow(Instant.parse(start).toString(), Instant.parse(end).toString())
      val run = store.open(UUID.fromString(instance), window)
      println(run)
      reconciliation.resume(run)
    }
    "resume" -> {
      require(args.size == 2)
      val state = reconciliation.resume(UUID.fromString(args[1]))
      println("run=${state.id} stage=${state.stage}")
    }
    else -> {
      require(args.size == 2)
      reconciliation.replay(UUID.fromString(args[1])).forEach(::println)
    }
  }
}

private fun exportClient(command: String, env: Map<String, String>, limits: ExportLimits): PaymentExportClient? {
  val endpoint = env["FINOPS_RECONCILIATION_SIMULATOR_URL"]
  val credential = env["FINOPS_SIMULATOR_EXPORT_CREDENTIAL"]
  return if (command != "replay" && endpoint != null && credential != null) {
    PaymentExportClient(URI(endpoint), credential, limits)
  } else {
    null
  }
}

private fun inspect(args: List<String>, jdbc: JdbcTemplate) {
  require(args.size == 2)
  val view = when (args[1]) {
    "runs" -> "run_status"
    "findings" -> "finding_status"
    "handoffs" -> "work_status"
    "audit" -> "audit_status"
    "coverage" -> "coverage_gap"
    else -> error("Unknown reconciliation view")
  }
  jdbc.queryForList("select * from finops_reconciliation.$view order by 1 desc limit 100").forEach(::println)
}

private fun disposition(args: List<String>, jdbc: JdbcTemplate) {
  require(args.size == DISPOSITION_ARGS)
  val values = args.drop(1).iterator()
  val command = UUID.fromString(values.next())
  val action = values.next()
  val kind = values.next()
  val target = values.next().toLong()
  val revision = values.next().toLong()
  println(
    jdbc.queryForObject(
      "select finops_reconciliation.disposition(?, ?, ?, ?, ?, ?, ?)", String::class.java,
      command, action, kind, target, revision, values.next(), values.next(),
    ),
  )
}

private data class RequeueCommand(
  val id: UUID,
  val work: Long,
  val revision: Long,
  val reason: String,
  val reference: String,
)

private fun requeue(args: List<String>, jdbc: JdbcTemplate, env: Map<String, String>) {
  require(args.size == REQUEUE_ARGS)
  val values = args.drop(1).iterator()
  val command = RequeueCommand(
    UUID.fromString(values.next()),
    values.next().toLong(),
    values.next().toLong(),
    values.next(),
    values.next(),
  )
  val saved = jdbc.queryForList(
    "select finops_reconciliation.prior_requeue(?, ?, ?, ?, ?) as result",
    command.id,
    command.work,
    command.revision,
    command.reason,
    command.reference,
  ).single()["result"]
  println(saved ?: sendRequeue(jdbc, env, command))
}

private fun sendRequeue(jdbc: JdbcTemplate, env: Map<String, String>, command: RequeueCommand): String? {
  val statusEnabled = env["FINOPS_PAYMENT_PROVIDER_ENABLED"].toBoolean()
  val token = if (statusEnabled) attestOriginal(jdbc, command.work, env) else null
  return jdbc.queryForObject(
    "select finops_reconciliation.requeue(?, ?, ?, ?, ?, ?, ?, ?)", String::class.java,
    command.id, command.work, command.revision, command.reason, command.reference, token,
    env["FINOPS_PAYMENT_SETTLEMENT_ENABLED"].toBoolean(), statusEnabled,
  )
}

internal fun operatorDb(env: Map<String, String>, prefix: String) = DriverManager.getConnection(
  requireNotNull(env["${prefix}_DB_URL"]),
  Properties().apply {
    setProperty("user", requireNotNull(env["${prefix}_DB_USER"]))
    setProperty("password", requireNotNull(env["${prefix}_DB_PASSWORD"]))
    setProperty("connectTimeout", "5")
    setProperty("socketTimeout", "15")
    setProperty("options", "-c statement_timeout=10000 -c idle_session_timeout=30000")
  },
)
