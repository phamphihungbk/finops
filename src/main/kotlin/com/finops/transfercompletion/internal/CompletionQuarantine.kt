package com.finops.transfercompletion.internal

import com.finops.eventdelivery.EventQuarantine
import com.finops.eventdelivery.TransferEventConsumer
import javax.sql.DataSource

internal typealias KafkaSource = com.finops.eventdelivery.KafkaSource

internal fun completionQuarantine(source: DataSource) = EventQuarantine(source, TransferEventConsumer.COMPLETION)
