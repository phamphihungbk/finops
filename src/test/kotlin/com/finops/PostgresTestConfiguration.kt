package com.finops

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

@TestConfiguration(proxyBeanMethods = false)
class PostgresTestConfiguration {
  @Bean
  @ServiceConnection
  fun postgres(): PostgreSQLContainer<*> =
    PostgreSQLContainer<Nothing>(DockerImageName.parse(System.getProperty("finops.postgres.image")))
}
