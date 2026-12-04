import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.spring)
  alias(libs.plugins.spring.boot)
  alias(libs.plugins.ktlint)
  alias(libs.plugins.detekt)
}

group = "com.finops"

repositories {
  mavenCentral()
}

val javaVersion = libs.versions.java.get()
val postgresImage =
  providers.fileContents(layout.projectDirectory.file("gradle/postgres.env")).asText.map { text ->
    Properties().apply { load(text.reader()) }.getProperty("FINOPS_POSTGRES_IMAGE")
  }

java {
  toolchain.languageVersion.set(JavaLanguageVersion.of(javaVersion))
}

kotlin {
  compilerOptions {
    jvmTarget.set(JvmTarget.fromTarget(javaVersion))
    freeCompilerArgs.add("-Xjsr305=strict")
  }
}

val jooqCodegen by sourceSets.creating

dependencies {
  implementation(platform(libs.spring.boot.bom))
  implementation(platform(libs.kotlin.bom))
  implementation(libs.spring.boot.web)
  implementation(libs.spring.boot.actuator)
  implementation(libs.spring.boot.jooq)
  implementation(libs.spring.boot.resource.server)
  implementation(libs.spring.boot.validation)
  implementation(libs.spring.kafka)
  implementation(libs.kotlin.reflect)
  implementation(libs.jackson.kotlin)
  implementation(libs.flyway.core)
  runtimeOnly(libs.flyway.postgresql)
  runtimeOnly(libs.postgresql)

  testImplementation(libs.spring.boot.test)
  testImplementation(libs.spring.boot.testcontainers)
  testImplementation(libs.testcontainers.postgresql)
  testImplementation(libs.spring.modulith.core)
  testImplementation(libs.kotest.property)
  testImplementation(libs.kotlinx.coroutines.core)
  testRuntimeOnly(libs.junit.launcher)

  add(jooqCodegen.implementationConfigurationName, platform(libs.spring.boot.bom))
  add(jooqCodegen.implementationConfigurationName, libs.jooq.codegen)
  add(jooqCodegen.implementationConfigurationName, libs.flyway.core)
  add(jooqCodegen.implementationConfigurationName, libs.testcontainers.postgresql)
  add(jooqCodegen.runtimeOnlyConfigurationName, libs.flyway.postgresql)
  add(jooqCodegen.runtimeOnlyConfigurationName, libs.postgresql)
  add(jooqCodegen.runtimeOnlyConfigurationName, libs.slf4j.simple)
}

val generatedJooq = layout.buildDirectory.dir("generated/sources/jooq/main")
val migrations = layout.projectDirectory.dir("src/main/resources/db/migration")

val generateJooq by tasks.registering(JavaExec::class) {
  group = "code generation"
  description = "Generates jOOQ sources from a disposable PostgreSQL database migrated by Flyway."
  classpath = jooqCodegen.runtimeClasspath
  javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
  mainClass.set("com.finops.build.JooqCodegen")
  args(postgresImage.get(), migrations.asFile.absolutePath, generatedJooq.get().asFile.absolutePath)
  inputs.dir(migrations).withPathSensitivity(PathSensitivity.RELATIVE)
  outputs.dir(generatedJooq)
}

sourceSets.main {
  java.srcDir(generateJooq)
}

tasks.compileKotlin {
  dependsOn(generateJooq)
}

springBoot {
  mainClass.set("com.finops.FinOpsApplicationKt")
}

tasks.register<JavaExec>("runSimulator") {
  group = "application"
  description = "Runs the separate loopback payment simulator."
  classpath = sourceSets.main.get().runtimeClasspath
  javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
  mainClass.set("com.finops.payment.internal.provider.SimulatorMainKt")
}

tasks.register<JavaExec>("runRiskSimulator") {
  group = "application"
  description = "Runs the separate loopback risk simulator."
  classpath = sourceSets.main.get().runtimeClasspath
  javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
  mainClass.set("com.finops.risk.internal.RiskSimulatorKt")
}

tasks.test {
  useJUnitPlatform()
  systemProperty("finops.postgres.image", postgresImage.get())
  systemProperty("finops.test.runtimeClasspath", sourceSets.test.get().runtimeClasspath.asPath)
}

ktlint {
  version.set(libs.versions.ktlint.engine)
  filter {
    exclude("**/build/generated/**")
  }
}

detekt {
  buildUponDefaultConfig = true
  config.setFrom(layout.projectDirectory.file("config/detekt/detekt.yml"))
  source.setFrom(files("src/main/kotlin", "src/test/kotlin"))
}
