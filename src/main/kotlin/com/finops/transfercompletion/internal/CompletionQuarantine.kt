package com.finops.transfercompletion.internal

import com.fasterxml.jackson.core.JsonProcessingException
import com.finops.eventdelivery.TransferCompletedCodec
import com.finops.eventdelivery.TransferCompletedV1
import java.nio.charset.CharacterCodingException
import java.time.DateTimeException
import javax.sql.DataSource
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.springframework.jdbc.core.JdbcTemplate

internal data class KafkaSource(val clusterId: String, val topicId: String)

internal class QuarantineMismatch : IllegalStateException("Quarantine source bytes do not match")

internal class InvalidCompletionRecord : IllegalArgumentException("Invalid completion record")

internal fun decodeCompletion(key: ByteArray?, value: ByteArray?): TransferCompletedV1 = try {
  TransferCompletedCodec.decode(key, value)
} catch (_: JsonProcessingException) {
  throw InvalidCompletionRecord()
} catch (_: CharacterCodingException) {
  throw InvalidCompletionRecord()
} catch (_: DateTimeException) {
  throw InvalidCompletionRecord()
} catch (_: IllegalArgumentException) {
  throw InvalidCompletionRecord()
}

internal class CompletionQuarantine(source: DataSource) {
  private val jdbc = JdbcTemplate(source)

  fun consume(
    source: KafkaSource,
    record: ConsumerRecord<ByteArray, ByteArray>,
    process: (TransferCompletedV1) -> Unit,
  ) {
    when (
      jdbc.queryForObject(
        "select finops_delivery.check_quarantine(?, ?, ?, ?, ?, ?, ?)",
        String::class.java,
        COMPLETION_CONSUMER_NAME,
        source.clusterId,
        source.topicId,
        record.partition(),
        record.offset(),
        record.key(),
        record.value(),
      )
    ) {
      "MATCH" -> return
      "ABSENT" -> Unit
      else -> throw QuarantineMismatch()
    }
    try {
      process(decodeCompletion(record.key(), record.value()))
    } catch (conflict: CompletionConflict) {
      quarantine(source, record, conflict.failureCode)
    } catch (_: InvalidCompletionRecord) {
      quarantine(source, record, "INVALID_RECORD")
    }
  }

  private fun quarantine(source: KafkaSource, record: ConsumerRecord<ByteArray, ByteArray>, code: String) {
    val result = jdbc.queryForObject(
      "select finops_delivery.quarantine_record(?, ?, ?, ?, ?, ?, ?, ?, ?)",
      String::class.java,
      COMPLETION_CONSUMER_NAME,
      source.clusterId,
      source.topicId,
      record.topic(),
      record.partition(),
      record.offset(),
      record.key(),
      record.value(),
      code,
    )
    if (result != "MATCH") throw QuarantineMismatch()
  }
}
