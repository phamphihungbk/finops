package com.finops.notification

import com.finops.notification.internal.NotificationDatabase
import com.finops.outbox.internal.KafkaOutboxPublisher
import com.finops.outbox.internal.OutboxWorker
import com.finops.transfercompletion.AuthenticatedKafka
import com.finops.transfercompletion.internal.completionListener
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest(properties = ["spring.flyway.target=20"])
internal class NotificationUpgradeTest : NotificationFixture() {
  @Autowired private lateinit var source: DataSource

  @Autowired private lateinit var worker: OutboxWorker

  @Test
  fun `NT-07 migrate an existing database while publisher and completion remain available`() {
    val completion = settings()
    val first = post()
    KafkaOutboxPublisher(worker, completion, AuthenticatedKafka.producer(completion)).use { publisher ->
      withDatabase(completion) { store ->
        running(completionListener(completion, process = store::process)) {
          assertThat(publisher.publishOne()).isTrue()
          val eventId = event(first)
          await("existing consumer completed before migration") {
            observer.jdbc.queryForObject(
              "select count(*) from finops_delivery.transfer_completion where event_id = ?",
              Int::class.java,
              eventId,
            ) == 1
          }
          Flyway.configure().dataSource(source).defaultSchema("finops").target("21").load().migrate()
          assertThat(published(eventId)).isTrue()
          val next = post()
          assertThat(publisher.publishOne()).isTrue()
          assertThat(published(event(next))).isTrue()
          val notifications = notificationEnvironment(completion)
          NotificationDatabase(notifications.settings.database).use { database ->
            running(notifyListener(notifications, database)) {
              await("new group reads both retained events") {
                observer.jdbc.queryForObject(
                  "select count(*) from finops_notifications.notification where event_id in (?, ?)",
                  Int::class.java,
                  eventId,
                  event(next),
                ) == 2
              }
            }
          }
        }
      }
    }
  }
}
