package com.finops.payment.internal

import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.payment.PaymentId
import com.finops.payment.PaymentIntent
import com.finops.payment.PaymentLifecycle
import com.finops.payment.PaymentObservation
import com.finops.payment.ProviderIntent
import com.finops.payment.ProviderOutcome
import com.finops.payment.ProviderRequestId
import com.finops.shared.Currency
import com.finops.shared.Money
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class PostgresPaymentRepository(private val jdbc: JdbcTemplate) {
  fun create(
    id: PaymentId,
    request: ProviderRequestId,
    actor: CustomerId,
    source: AccountId,
    intent: ProviderIntent,
  ): PaymentIntent? = jdbc.query(
    "select * from finops.create_payment_intent(?, ?, ?, ?, ?, ?, ?)",
    { rs, _ -> rs.payment() }, id.value, request.value, actor.value, source.value,
    intent.beneficiaryReference, intent.amount.minorUnits, intent.amount.currency.name,
  ).singleOrNull()

  fun find(id: PaymentId): PaymentIntent? = jdbc.query(
    "select * from finops.payment where id = ?",
    { rs, _ -> rs.payment() },
    id.value,
  ).singleOrNull()

  fun record(id: PaymentId, expectedVersion: Long, observation: PaymentObservation): String = when (observation) {
    is PaymentObservation.Snapshot -> checkNotNull(
      jdbc.queryForObject(
        "select finops.record_payment_observation(?, ?, ?, ?, ?, ?, ?, ?, null)",
        String::class.java,
        id.value,
        expectedVersion,
        observation.requestId.value,
        observation.intent.beneficiaryReference,
        observation.intent.amount.minorUnits, observation.intent.amount.currency.name, observation.outcome.name,
        observation.revision,
      ),
    )
    is PaymentObservation.Ambiguous -> checkNotNull(
      jdbc.queryForObject(
        "select finops.record_payment_observation(?, ?, null, null, null, null, null, null, ?)",
        String::class.java,
        id.value,
        expectedVersion,
        observation.attempt,
      ),
    )
  }

  private fun ResultSet.payment(): PaymentIntent {
    val request = ProviderRequestId(getObject("provider_request_id", UUID::class.java))
    val intent = ProviderIntent(
      getString("beneficiary_reference"),
      Money.ofMinorUnits(getLong("amount_minor"), Currency.valueOf(getString("currency"))),
    )
    val evidence = getString("provider_outcome")?.let {
      PaymentObservation.Snapshot(request, getLong("provider_revision"), intent, ProviderOutcome.valueOf(it))
    }
    return PaymentIntent(
      PaymentId(getObject("id", UUID::class.java)), request,
      CustomerId(
        getObject("initiated_by", UUID::class.java),
      ),
      AccountId(getObject("source_account_id", UUID::class.java)),
      intent, PaymentLifecycle.valueOf(getString("lifecycle")), getLong("version"), evidence,
      getObject("ambiguous_attempt", Long::class.javaObjectType)?.let(PaymentObservation::Ambiguous),
      getObject("created_at", OffsetDateTime::class.java).toInstant(),
      getObject("updated_at", OffsetDateTime::class.java).toInstant(),
    )
  }
}
