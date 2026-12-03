package com.finops

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration
import org.springframework.boot.runApplication

@SpringBootApplication(exclude = [KafkaAutoConfiguration::class])
class FinOpsApplication

fun main(vararg args: String) {
  runApplication<FinOpsApplication>(*args)
}
