package com.finops

import org.junit.jupiter.api.Test
import org.springframework.modulith.core.ApplicationModules

class ArchitectureTest {
  @Test
  fun `business modules respect declared boundaries`() {
    ApplicationModules.of(FinOpsApplication::class.java).verify()
  }
}
