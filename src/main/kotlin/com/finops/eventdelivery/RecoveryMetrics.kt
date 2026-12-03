package com.finops.eventdelivery

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.binder.MeterBinder
import javax.sql.DataSource
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate

class RecoveryMetrics(source: DataSource, private val publication: Boolean) : MeterBinder {
  private val jdbc = JdbcTemplate(source)

  override fun bindTo(registry: MeterRegistry) {
    if (publication) {
      bind(registry, "finops.kafka.outbox.pending", "finops.outbox_backlog()", "pending")
      bind(registry, "finops.kafka.outbox.parked", "finops.outbox_backlog()", "parked")
      bind(registry, "finops.kafka.outbox.oldest.seconds", "finops.outbox_backlog()", "oldest_age_seconds")
    } else {
      bind(registry, "finops.kafka.quarantine.unresolved", "finops_delivery.recovery_totals()", "unresolved")
      bind(registry, "finops.kafka.quarantine.resolved", "finops_delivery.recovery_totals()", "resolved")
      for (outcome in listOf("applied", "duplicates", "failed", "interrupted")) {
        Gauge.builder("finops.kafka.replay.attempts", this) { it.read("finops_delivery.recovery_totals()", outcome) }
          .tag("outcome", outcome).register(registry)
      }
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
