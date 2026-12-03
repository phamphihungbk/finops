package com.finops.eventdelivery

import java.util.concurrent.ThreadLocalRandom
import kotlin.math.roundToLong

private const val MAX_RETRY_MILLIS = 86_400_000
private const val CONSUMER_FIRST_MILLIS = 1_000
private const val CONSUMER_SECOND_MILLIS = 2_000
private const val CONSUMER_PROBE_MILLIS = 30_000
private const val PUBLISHER_FIRST_MILLIS = 30_000
private const val PUBLISHER_SECOND_MILLIS = 60_000
private const val PUBLISHER_PROBE_MILLIS = 120_000
private const val MIN_JITTER_FACTOR = 0.8
private const val MAX_JITTER_FACTOR = 1.2

class RecoveryTiming(var firstMillis: Int, var secondMillis: Int, var probeMillis: Int) {
  fun jitteredDelay(failures: Int): Long {
    val delay = when (failures) {
      0, 1 -> firstMillis
      2 -> secondMillis
      else -> probeMillis
    }
    return (delay * ThreadLocalRandom.current().nextDouble(MIN_JITTER_FACTOR, MAX_JITTER_FACTOR)).roundToLong()
  }

  internal fun verify() {
    require(firstMillis in 1..MAX_RETRY_MILLIS && secondMillis in firstMillis..MAX_RETRY_MILLIS)
    require(probeMillis in secondMillis..MAX_RETRY_MILLIS)
  }

  companion object {
    fun publication() = RecoveryTiming(PUBLISHER_FIRST_MILLIS, PUBLISHER_SECOND_MILLIS, PUBLISHER_PROBE_MILLIS)

    fun consumption() = RecoveryTiming(CONSUMER_FIRST_MILLIS, CONSUMER_SECOND_MILLIS, CONSUMER_PROBE_MILLIS)
  }
}
