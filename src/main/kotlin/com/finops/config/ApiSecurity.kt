package com.finops.config

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.DispatcherType
import jakarta.servlet.http.HttpServletResponse
import java.net.URI
import java.util.Base64
import javax.crypto.spec.SecretKeySpec
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.core.env.Environment
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.security.config.Customizer
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.jwt.JwtClaimValidator
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.AccessDeniedHandler

private const val HS256_MIN_KEY_BYTES = 32

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
internal class ApiSecurity(private val json: ObjectMapper, private val environment: Environment) {
  @Bean
  fun apiSecurityFilterChain(http: HttpSecurity): SecurityFilterChain {
    val unauthorized = AuthenticationEntryPoint { _, response, _ ->
      response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
      writeProblem(response, HttpStatus.UNAUTHORIZED, "authentication-required", "A valid bearer token is required.")
    }
    val forbidden = AccessDeniedHandler { _, response, _ ->
      writeProblem(response, HttpStatus.FORBIDDEN, "access-denied", "The caller cannot perform this operation.")
    }
    return http
      .csrf { it.disable() }
      .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
      .authorizeHttpRequests {
        it.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
          .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll()
          .requestMatchers(HttpMethod.POST, "/api/v1/accounts").hasAuthority("SCOPE_accounts:customer")
          .requestMatchers(HttpMethod.GET, "/api/v1/accounts", "/api/v1/accounts/*", "/api/v1/accounts/*/balance")
          .hasAuthority("SCOPE_accounts:customer")
          .requestMatchers(
            HttpMethod.POST,
            "/api/v1/accounts/*/activate",
            "/api/v1/accounts/*/block",
            "/api/v1/accounts/*/unblock",
          ).hasAuthority("SCOPE_accounts:admin")
        if (environment.getProperty("finops.transfers.enabled").equals("true", ignoreCase = true)) {
          it.requestMatchers(HttpMethod.POST, "/api/v1/transfers").hasAuthority("SCOPE_accounts:customer")
            .requestMatchers(HttpMethod.GET, "/api/v1/transfers/*", "/api/v1/accounts/*/transfers")
            .hasAuthority("SCOPE_accounts:customer")
        }
        if (environment.getProperty("finops.transfers.reversals.enabled").equals("true", ignoreCase = true)) {
          it.requestMatchers(HttpMethod.POST, "/api/v1/transfers/*/reversals").hasAuthority("SCOPE_accounts:admin")
        }
        it.anyRequest().denyAll()
      }
      .exceptionHandling { it.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden) }
      .oauth2ResourceServer {
        it.jwt(Customizer.withDefaults()).authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden)
      }
      .build()
  }

  private fun writeProblem(response: HttpServletResponse, status: HttpStatus, code: String, detail: String) {
    val problem = ProblemDetail.forStatusAndDetail(status, detail)
    problem.type = URI.create("urn:finops:problem:$code")
    response.status = status.value()
    response.contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
    json.writeValue(response.outputStream, problem)
  }
}

@Configuration(proxyBeanMethods = false)
@Profile("local | test | kind")
internal class SyntheticTokenConfiguration {
  @Bean
  fun syntheticJwtDecoder(@Value("\${finops.auth.local-key}") encodedKey: String): JwtDecoder {
    val key = Base64.getDecoder().decode(encodedKey)
    require(key.size >= HS256_MIN_KEY_BYTES) { "Local JWT signing key must contain at least 32 bytes" }
    return NimbusJwtDecoder.withSecretKey(SecretKeySpec(key, "HmacSHA256")).build().apply {
      setJwtValidator(
        DelegatingOAuth2TokenValidator(
          JwtValidators.createDefaultWithIssuer("urn:finops:local"),
          JwtClaimValidator<List<String>>("aud") { it?.contains("finops") == true },
          JwtClaimValidator<Any>("exp") { it != null },
        ),
      )
    }
  }
}
