package com.finops

import com.finops.eventoperator.runRecoveryCli
import com.finops.reconciliation.runReconciliationCli
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration
import org.springframework.boot.runApplication

@SpringBootApplication(exclude = [KafkaAutoConfiguration::class])
class FinOpsApplication

fun main(vararg args: String) {
  if (args.firstOrNull() == "kind-job") {
    runKindJob(args.drop(1))
  } else if (args.firstOrNull() == "reconciliation") {
    runCatching { runReconciliationCli(args.drop(1)) }.getOrElse { failure ->
      if (failure !is Exception) throw failure
      System.err.println("Reconciliation command failed (${failure.javaClass.simpleName})")
      kotlin.system.exitProcess(1)
    }
  } else if (args.firstOrNull() == "event-recovery") {
    runCatching { runRecoveryCli(args.drop(1)) }.getOrElse { failure ->
      if (failure !is Exception) throw failure
      System.err.println("Recovery command failed (${failure.javaClass.simpleName})")
      kotlin.system.exitProcess(1)
    }
  } else {
    runApplication<FinOpsApplication>(*args)
  }
}
