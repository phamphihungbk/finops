package com.finops.payment.internal.provider

import com.finops.payment.internal.settlement.PaymentReversalLookup
import com.finops.payment.internal.settlement.ReversalConfirmationStore
import java.net.URI
import java.time.Duration
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

private const val DEFAULT_OVERALL_SECONDS = 4L
private const val DEFAULT_CONNECT_MILLIS = 500L
private const val DEFAULT_MIN_BACKOFF_MILLIS = 50L
private const val DEFAULT_MAX_BACKOFF_MILLIS = 150L

@ConfigurationProperties("finops.payment.provider")
internal data class ProviderSettings(
  val baseUrl: URI,
  val maxConcurrent: Int = 8,
  val overall: Duration = Duration.ofSeconds(DEFAULT_OVERALL_SECONDS),
  val connect: Duration = Duration.ofMillis(DEFAULT_CONNECT_MILLIS),
  val attempt: Duration = Duration.ofSeconds(1),
  val maxAttempts: Int = 3,
  val minBackoff: Duration = Duration.ofMillis(DEFAULT_MIN_BACKOFF_MILLIS),
  val maxBackoff: Duration = Duration.ofMillis(DEFAULT_MAX_BACKOFF_MILLIS),
  val evidenceTimeout: Duration = Duration.ofSeconds(1),
) {
  init {
    val loopback = baseUrl.host in setOf("127.0.0.1", "localhost", "[::1]")
    require(baseUrl.scheme == "https" || (baseUrl.scheme == "http" && loopback)) { "Invalid simulator transport" }
    require(
      baseUrl.host != null && baseUrl.rawUserInfo == null && baseUrl.rawQuery == null &&
        baseUrl.rawFragment == null && baseUrl.rawPath in setOf("", "/"),
    ) { "Simulator URL must be an origin" }
    require(maxConcurrent > 0 && maxAttempts > 0)
    require(
      listOf(overall, connect, attempt, minBackoff, maxBackoff, evidenceTimeout).all {
        it >= Duration.ofMillis(1) && it <= Duration.ofHours(1)
      },
    )
    require(minBackoff <= maxBackoff)
  }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "finops.payment.provider", name = ["enabled"], havingValue = "true")
@EnableConfigurationProperties(ProviderSettings::class)
internal class ProviderConfiguration {
  @Bean
  fun simulatorClient(settings: ProviderSettings): SimulatorHttpClient {
    val credential = requireNotNull(System.getenv("FINOPS_SIMULATOR_CREDENTIAL")) {
      "FINOPS_SIMULATOR_CREDENTIAL is required for simulator integration"
    }
    return SimulatorHttpClient(settings, credential)
  }

  @Bean
  fun paymentReversalLookup(
    settings: ProviderSettings,
    client: SimulatorHttpClient,
    store: ReversalConfirmationStore,
  ): PaymentReversalLookup = PaymentReversalLookup(settings, client, store)
}
