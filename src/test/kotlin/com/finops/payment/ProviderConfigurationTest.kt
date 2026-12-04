package com.finops.payment

import com.finops.payment.internal.provider.ProviderConfiguration
import com.finops.payment.internal.provider.ProviderSettings
import com.finops.payment.internal.provider.SimulatorHttpClient
import java.net.URI
import java.time.Duration
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner

internal class ProviderConfigurationTest {
  private val runner = ApplicationContextRunner().withUserConfiguration(ProviderConfiguration::class.java)

  @Test
  fun `PI-01 default configuration requires no simulator or client`() {
    runner.run { context ->
      assertThat(context).hasNotFailed().doesNotHaveBean(SimulatorHttpClient::class.java)
    }
  }

  @Test
  fun `PI-02 enabled integration requires a valid origin credential and bounds`() {
    runner.withPropertyValues("finops.payment.provider.enabled=true").run { assertThat(it).hasFailed() }
    // A blank environment credential is rejected by the same constructor used during activation.
    val url = URI("http://127.0.0.1:8091")
    assertThatIllegalArgumentException().isThrownBy { SimulatorHttpClient(ProviderSettings(url), " ") }
    assertThatIllegalArgumentException().isThrownBy { ProviderSettings(url, maxConcurrent = 0) }
    assertThatIllegalArgumentException().isThrownBy { ProviderSettings(url, attempt = Duration.ZERO) }
    assertThatIllegalArgumentException().isThrownBy { ProviderSettings(URI("http://example.test")) }
  }
}
