package com.finops.transfercompletion.internal

import com.finops.eventdelivery.RecoveryTiming
import java.sql.SQLException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.OffsetOutOfRangeException
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.AuthenticationException
import org.apache.kafka.common.errors.AuthorizationException
import org.apache.kafka.common.errors.RetriableException
import org.slf4j.LoggerFactory
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.kafka.listener.CommonErrorHandler
import org.springframework.kafka.listener.ConsumerAwareRebalanceListener
import org.springframework.kafka.listener.MessageListenerContainer

private const val TRANSIENT_PROBE_STAGE = 3

internal class AssignmentBackoff : IllegalStateException("Kafka partition startup delay has not elapsed")

internal class CompletionPartitionRecovery(private val timing: RecoveryTiming) : ConsumerAwareRebalanceListener {
  private val log = LoggerFactory.getLogger(javaClass)
  private val timers = ScheduledThreadPoolExecutor(1) { work ->
    Thread(work, "transfer-completion-retry").apply { isDaemon = true }
  }.apply { removeOnCancelPolicy = true }
  private val assignments = mutableMapOf<TopicPartition, Assignment>()
  lateinit var container: MessageListenerContainer

  private class Assignment {
    var failures = 0
    var waiting = false
    var initializing = true
    var scheduledVersion = 0L
    var timer: ScheduledFuture<*>? = null
    var source: KafkaSource? = null
  }

  @Synchronized
  fun source(partition: TopicPartition, resolve: () -> KafkaSource): KafkaSource {
    val assignment = checkNotNull(assignments[partition])
    if (assignment.initializing) throw AssignmentBackoff()
    return assignment.source ?: resolve().also { assignment.source = it }
  }

  @Synchronized
  fun processed(partition: TopicPartition) {
    assignments[partition]?.failures = 0
  }

  val blockedCount: Int
    @Synchronized get() = assignments.values.count { it.waiting }

  @Synchronized
  fun block(partition: TopicPartition, retry: Boolean, offset: Long?, reason: String) {
    val assigned = assignments[partition] ?: return
    if (!assigned.waiting) log.warn("Completion partition {} blocked at {} ({})", partition, offset, reason)
    assigned.waiting = true
    container.pausePartition(partition)
    assigned.timer?.cancel(false)
    assigned.timer = null
    assigned.scheduledVersion++
    if (retry) {
      assigned.failures = (assigned.failures + 1).coerceAtMost(TRANSIENT_PROBE_STAGE)
      schedule(partition, assigned, timing.jitteredDelay(assigned.failures))
    }
  }

  private fun schedule(partition: TopicPartition, assignment: Assignment, delay: Long) {
    val version = ++assignment.scheduledVersion
    assignment.timer = timers.schedule({ resume(partition, assignment, version) }, delay, MILLISECONDS)
  }

  @Synchronized
  private fun resume(partition: TopicPartition, assignment: Assignment, version: Long) {
    if (assignments[partition] !== assignment || assignment.scheduledVersion != version) return
    assignment.timer = null
    assignment.waiting = false
    assignment.initializing = false
    container.resumePartition(partition)
  }

  @Synchronized
  override fun onPartitionsAssigned(consumer: Consumer<*, *>, partitions: Collection<TopicPartition>) {
    if (partitions.isEmpty()) return
    val committed = consumer.committed(partitions.toSet())
    val beginning = consumer.beginningOffsets(partitions)
    val end = consumer.endOffsets(partitions)
    for (partition in partitions) {
      if (assignments.containsKey(partition)) continue
      val assignment = Assignment()
      assignments[partition] = assignment
      val first = beginning.getValue(partition)
      val position = committed[partition]?.offset() ?: first
      if (position !in first..end.getValue(partition)) {
        block(partition, false, position, "OFFSET_GAP $first..${end.getValue(partition)}")
      } else {
        consumer.seek(partition, position)
        container.pausePartition(partition)
        schedule(partition, assignment, timing.jitteredDelay(0))
      }
    }
  }

  override fun onPartitionsRevokedBeforeCommit(consumer: Consumer<*, *>, partitions: Collection<TopicPartition>) {
    revoke(partitions)
  }

  override fun onPartitionsLost(consumer: Consumer<*, *>, partitions: Collection<TopicPartition>) {
    revoke(partitions)
  }

  @Synchronized
  private fun revoke(partitions: Collection<TopicPartition>) {
    for (partition in partitions) {
      assignments.remove(partition)?.timer?.cancel(false)
      container.resumePartition(partition)
    }
  }

  @Synchronized
  fun close() {
    revoke(assignments.keys.toList())
    timers.shutdownNow()
  }
}

internal class CompletionPartitionErrors(private val recovery: CompletionPartitionRecovery) : CommonErrorHandler {
  override fun seeksAfterHandling() = true

  override fun isAckAfterHandle() = false

  override fun handleRemaining(
    failure: Exception,
    records: List<ConsumerRecord<*, *>>,
    consumer: Consumer<*, *>,
    container: MessageListenerContainer,
  ) {
    val failed = records.first()
    val partition = TopicPartition(failed.topic(), failed.partition())
    consumer.seek(partition, failed.offset())
    val cause = generateSequence<Throwable>(failure) { it.cause }.last()
    if (cause !is AssignmentBackoff) {
      recovery.block(partition, transient(failure), failed.offset(), cause.javaClass.simpleName)
    }
  }

  override fun handleOtherException(
    failure: Exception,
    consumer: Consumer<*, *>,
    container: MessageListenerContainer,
    batchListener: Boolean,
  ) {
    if (failure is OffsetOutOfRangeException) {
      failure.offsetOutOfRangePartitions().forEach { (partition, offset) ->
        recovery.block(partition, false, offset, "OFFSET_GAP")
      }
    } else {
      val current = consumer.assignment()
      if (current.isEmpty() && !transient(failure)) container.stop {}
      current.forEach { recovery.block(it, transient(failure), null, failure.javaClass.simpleName) }
    }
  }

  private fun transient(failure: Throwable): Boolean {
    val causes = generateSequence(failure) { it.cause }.toList()
    val states = causes.filterIsInstance<SQLException>().mapNotNull { it.sqlState }
    return when {
      causes.any { it is AuthenticationException || it is AuthorizationException } -> false
      states.any { it.startsWith("28") || it == "42501" || it == "3D000" } -> false
      else -> causes.any { it is RetriableException || it is CannotGetJdbcConnectionException } ||
        states.any { it.startsWith("08") || it in transientDatabaseStates }
    }
  }
}

private val transientDatabaseStates = setOf("40001", "40P01", "55P03", "57P01", "57P03")
