package com.finops

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class FinOpsApplication

fun main(vararg args: String) {
  runApplication<FinOpsApplication>(*args)
}
