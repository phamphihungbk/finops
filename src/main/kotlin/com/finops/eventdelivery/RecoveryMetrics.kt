package com.finops.eventdelivery

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.binder.MeterBinder
import javax.sql.DataSource
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate

class RecoveryMetrics internal constructor(
  source: DataSource,
  private val publication: Boolean,
  private val consumer: TransferEventConsumer,
) : MeterBinder {
  constructor(source: DataSource, publication: Boolean) : this(source, publication, TransferEventConsumer.COMPLETION)

  private val jdbc = JdbcTemplate(source)

  override fun bindTo(registry: MeterRegistry) {
    if (publication) {
      bind(registry, "finops.kafka.outbox.pending", "finops.outbox_backlog()", "pending")
      bind(registry, "finops.kafka.outbox.parked", "finops.outbox_backlog()", "parked")
      bind(registry, "finops.kafka.outbox.oldest.seconds", "finops.outbox_backlog()", "oldest_age_seconds")
    } else {
      bindConsumer(registry)
    }
  }

  private fun bindConsumer(registry: MeterRegistry) {
    val prefix = if (consumer == TransferEventConsumer.COMPLETION) "finops.kafka" else "finops.kafka.notifications"
    val totals = "${consumer.schema}.recovery_totals()"
    bind(registry, "$prefix.quarantine.unresolved", totals, "unresolved")
    bind(registry, "$prefix.quarantine.resolved", totals, "resolved")
    for (outcome in listOf("applied", "duplicates", "failed", "interrupted")) {
      Gauge.builder("$prefix.replay.attempts", this) { it.read(totals, outcome) }
        .tag("outcome", outcome).register(registry)
    }
  }

  private fun bind(registry: MeterRegistry, name: String, source: String, column: String) {
    Gauge.builder(name, this) { it.read(source, column) }.register(registry)
  }

  private fun read(source: String, column: String): Double = try {
    jdbc.queryForObject("select $column from $source", Double::class.java) ?: Double.NaN
  } catch (_: DataAccessException) {
    Double.NaN
  }
}
