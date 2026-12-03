package com.finops

import com.finops.eventoperator.runRecoveryCli
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration
import org.springframework.boot.runApplication

@SpringBootApplication(exclude = [KafkaAutoConfiguration::class])
class FinOpsApplication

fun main(vararg args: String) {
  if (args.firstOrNull() == "event-recovery") {
    runCatching { runRecoveryCli(args.drop(1)) }.getOrElse { failure ->
      if (failure !is Exception) throw failure
      System.err.println("Recovery command failed (${failure.javaClass.simpleName})")
      kotlin.system.exitProcess(1)
    }
  } else {
    runApplication<FinOpsApplication>(*args)
  }
}
