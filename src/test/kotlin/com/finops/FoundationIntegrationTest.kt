package com.finops

import com.fasterxml.jackson.databind.JsonNode
import com.finopsdb.jooq.Finops
import com.zaxxer.hikari.HikariDataSource
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(FoundationIntegrationTest.PostgresConfiguration::class)
class FoundationIntegrationTest @Autowired constructor(
  private val dataSource: DataSource,
  private val flyway: Flyway,
  private val dsl: DSLContext,
  private val jdbc: JdbcTemplate,
  private val transactions: TransactionTemplate,
  private val http: TestRestTemplate,
) {
  @Test
  fun `Flyway applies the application schema migration on PostgreSQL`() {
    assertThat(dataSource).isInstanceOf(HikariDataSource::class.java)
    assertThat(jdbc.queryForObject("select current_database()", String::class.java)).isEqualTo("test")
    flyway.validate()
    assertThat(flyway.info().applied().mapNotNull { it.version?.version }).contains("1")

    val schemaComment = jdbc.queryForObject(
      "select obj_description(to_regnamespace(?), 'pg_namespace')",
      String::class.java,
      Finops.FINOPS.name,
    )
    assertThat(schemaComment).isEqualTo("FinOps application schema")
  }

  @Test
  fun `jOOQ uses the Spring transaction connection`() {
    transactions.executeWithoutResult {
      val jdbcPid = jdbc.queryForObject("select pg_backend_pid()", Int::class.javaObjectType)
      val jooqPid = requireNotNull(dsl.fetchOne("select pg_backend_pid()")).get(0, Int::class.javaObjectType)
      assertThat(jooqPid).isNotNull().isEqualTo(jdbcPid)
    }
  }

  @Test
  fun `Actuator reports application health and probes`() {
    for (path in listOf("/actuator/health", "/actuator/health/readiness", "/actuator/health/liveness")) {
      val response = http.getForEntity(path, JsonNode::class.java)
      assertThat(response.statusCode).describedAs(path).isEqualTo(HttpStatus.OK)
      assertThat(response.body?.path("status")?.asText()).describedAs(path).isEqualTo("UP")
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  class PostgresConfiguration {
    @Bean
    @ServiceConnection
    fun postgres(): PostgreSQLContainer<*> =
      PostgreSQLContainer<Nothing>(DockerImageName.parse(System.getProperty("finops.postgres.image")))
  }
}
