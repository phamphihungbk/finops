package com.finops.build;

import org.flywaydb.core.Flyway;
import org.jooq.codegen.GenerationTool;
import org.jooq.meta.jaxb.Configuration;
import org.jooq.meta.jaxb.Database;
import org.jooq.meta.jaxb.Generate;
import org.jooq.meta.jaxb.Generator;
import org.jooq.meta.jaxb.Jdbc;
import org.jooq.meta.jaxb.Target;
import org.jooq.meta.postgres.PostgresDatabase;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

public final class JooqCodegen {
  private static final String SCHEMA = "finops";

  private JooqCodegen() {}

  public static void main(String[] args) throws Exception {
    try (var postgres = new PostgreSQLContainer<>(DockerImageName.parse(args[0]))) {
      postgres.start();
      Flyway.configure()
          .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
          .defaultSchema(SCHEMA)
          .locations("filesystem:" + args[1])
          .load()
          .migrate();

      GenerationTool.generate(new Configuration()
          .withJdbc(new Jdbc()
              .withDriver("org.postgresql.Driver")
              .withUrl(postgres.getJdbcUrl())
              .withUser(postgres.getUsername())
              .withPassword(postgres.getPassword()))
          .withGenerator(new Generator()
              .withDatabase(new Database()
                  .withName(PostgresDatabase.class.getName())
                  .withInputSchema(SCHEMA)
                  .withExcludes("flyway_schema_history"))
              .withGenerate(new Generate()
                  .withEmptySchemas(true)
                  .withGeneratedAnnotationDate(false))
              .withTarget(new Target()
                  .withPackageName("com.finopsdb.jooq")
                  .withDirectory(args[2])
                  .withClean(true))));
    }
  }
}
