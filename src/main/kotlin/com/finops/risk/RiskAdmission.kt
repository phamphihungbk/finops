package com.finops.risk

import com.finops.risk.internal.RiskDecisionClient
import com.finops.risk.internal.RiskHttpClient
import com.finops.risk.internal.riskJson
import com.finops.shared.sqlState
import java.net.URI
import java.time.Duration
import java.util.UUID
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionSynchronizationManager

internal const val RISK_EXPIRED_SQL_STATE = "FR005"

internal enum class RiskRejection { LIMIT_EXCEEDED, RISK_DENIED, RISK_UNAVAILABLE }

internal fun RuntimeException.riskRejection(): RiskRejection? = when (sqlState()) {
  "FR001" -> RiskRejection.LIMIT_EXCEEDED
  "FR002" -> RiskRejection.RISK_DENIED
  "FR003", "FR004", RISK_EXPIRED_SQL_STATE -> RiskRejection.RISK_UNAVAILABLE
  else -> null
}

internal fun requireOutsideRiskTransaction() {
  if (TransactionSynchronizationManager.isActualTransactionActive() ||
    TransactionSynchronizationManager.getResourceMap().isNotEmpty()
  ) {
    throw IllegalTransactionStateException("Risk admission requires no ambient transaction")
  }
}

@Service
internal class RiskAdmission(private val jdbc: JdbcTemplate, private val client: ObjectProvider<RiskDecisionClient>) {
  fun enabled(): Boolean {
    val installed = jdbc.queryForObject(
      "select to_regprocedure('finops_risk.is_active()') is not null",
      Boolean::class.java,
    )
    return installed == true && jdbc.queryForObject("select finops_risk.is_active()", Boolean::class.java) == true
  }

  fun refreshIfNeeded(request: RiskRequest, envelope: RiskEnvelope?, expired: Boolean): RiskEnvelope? {
    val elapsed = envelope != null && jdbc.queryForObject(
      "select finops_risk.approval_expired(?)",
      Boolean::class.java,
      envelope.expiresAtMs,
    ) == true
    return if (expired || elapsed) decide(request) else envelope
  }

  fun decide(request: RiskRequest): RiskEnvelope? {
    requireOutsideRiskTransaction()
    return client.ifAvailable?.decide(request)
  }

  fun authorize(kind: RiskKind, target: UUID, envelope: RiskEnvelope?) {
    check(TransactionSynchronizationManager.isActualTransactionActive())
    jdbc.queryForList(
      "select finops_risk.authorize(?, ?, ?::jsonb)",
      kind.name,
      target,
      envelope?.let(riskJson::writeValueAsString),
    )
  }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "finops.risk", name = ["enabled"], havingValue = "true")
internal class RiskConfiguration {
  @Bean
  fun riskDecisionClient(
    @Value("\${finops.risk.url}") url: URI,
    @Value("\${finops.risk.timeout:PT2S}") timeout: Duration,
  ): RiskDecisionClient = RiskHttpClient(url, requireNotNull(System.getenv("FINOPS_RISK_BEARER")), timeout)
}
