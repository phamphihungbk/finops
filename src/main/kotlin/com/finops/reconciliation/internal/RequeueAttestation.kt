package com.finops.reconciliation.internal

import com.finops.payment.PaymentObservation
import com.finops.payment.PaymentStatusProbe
import com.finops.payment.ProviderIntent
import com.finops.payment.ProviderRequestId
import com.finops.payment.VerifiedProviderStatus
import com.finops.payment.exportLimitsFrom
import com.finops.reconciliation.operatorDb
import com.finops.shared.Currency
import com.finops.shared.Money
import java.net.URI
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

internal fun attestOriginal(jdbc: JdbcTemplate, work: Long, env: Map<String, String>): UUID? {
  val endpoint = env["FINOPS_RECONCILIATION_SIMULATOR_URL"]
  val credential = env["FINOPS_SIMULATOR_CREDENTIAL"]
  if (endpoint == null || credential == null || env["FINOPS_RECONCILIATION_VERIFIER_DB_URL"] == null) return null
  val candidate = jdbc.queryForList("select * from finops_reconciliation.requeue_candidate(?)", work).singleOrNull()
  return (candidate?.get("instance") as? UUID)?.let { pin ->
    val probe = PaymentStatusProbe(URI(endpoint), credential, exportLimitsFrom(env).timeout)
    val needsProbe = candidate["conflict"] == true || candidate["needs_status"] == true
    if (needsProbe) checkedStatus(probe, pin, candidate)?.let { persistAttestation(env, pin, it.evidence) } else null
  }
}

private fun checkedStatus(probe: PaymentStatusProbe, pin: UUID, candidate: Map<String, Any>): VerifiedProviderStatus? {
  val request = ProviderRequestId(candidate["request_id"] as UUID)
  val currency = Currency.valueOf(candidate["currency"] as String)
  val amount = Money.ofMinorUnits(candidate["amount_minor"] as Long, currency)
  val intent = ProviderIntent(candidate["beneficiary"] as String, amount)
  return probe.status(pin, request, intent)
}

private fun persistAttestation(env: Map<String, String>, pin: UUID, evidence: PaymentObservation.Snapshot?): UUID? =
  operatorDb(env, "FINOPS_RECONCILIATION_VERIFIER").use { connection ->
    JdbcTemplate(SingleConnectionDataSource(connection, true)).queryForObject(
      "select finops_reconciliation.attest_pin(?, ?, ?, ?)",
      UUID::class.java,
      pin,
      evidence?.requestId?.value,
      evidence?.revision,
      evidence?.outcome?.name,
    )
  }
