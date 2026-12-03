package com.finops.outbox.internal

import com.finops.eventdelivery.RecoveryMetrics
import javax.sql.DataSource
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = ["finops.kafka.enabled"], havingValue = "true")
internal class OutboxRecoveryConfiguration {
  @Bean
  fun outboxRecoveryMetrics(source: DataSource) = RecoveryMetrics(source, true)
}
