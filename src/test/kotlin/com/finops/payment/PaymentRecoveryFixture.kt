package com.finops.payment

import com.finops.payment.internal.provider.SubmissionPin
import com.finops.payment.internal.provider.SubmissionStore
import com.finops.payment.internal.recovery.PaymentRecoveryWorker
import com.finops.payment.internal.recovery.RecoverySettings
import com.finops.payment.internal.recovery.RecoveryStatus
import com.finops.payment.internal.recovery.RecoveryStore
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.TransactionExecutionListener

@SpringBootTest(properties = ["test.phase55=true", "finops.payment.settlement.enabled=true"])
internal abstract class PaymentRecoveryFixture : SettlementFixture() {
  @Autowired protected lateinit var submissions: SubmissionStore

  @Autowired protected lateinit var recovery: RecoveryStore

  protected val settings = RecoverySettings(lease = Duration.ofSeconds(15))

  @BeforeEach
  fun clearRecoveryQueue() {
    // This recovery test context has its own PostgreSQL container and no background worker.
    observer.execute("truncate finops.payment_recovery, finops_reconciliation.recovery_release")
  }

  protected fun start(
    payment: PaymentIntent = reserved(),
    instance: UUID = UUID.randomUUID(),
    close: Boolean = true,
  ): SubmissionPin {
    val pin = SubmissionPin(payment, instance)
    check(submissions.start(pin, payment.version, budget, Duration.ofSeconds(30)) == "STARTED")
    if (close) check(submissions.closeDispatch(pin, budget))
    return pin
  }

  protected fun terminal(outcome: ProviderOutcome): PaymentIntent {
    val pin = start()
    check(submissions.record(pin, evidence(pin.payment, 1, outcome), budget) == "RECORDED")
    return reload(pin.payment)
  }

  protected fun work(payment: PaymentIntent, kind: String = "OUTCOME") = observer.queryForMap(
    "select * from finops.payment_recovery where payment_id = ? and kind = ?",
    payment.id.value,
    kind,
  )

  protected fun workId(payment: PaymentIntent, kind: String = "OUTCOME") = work(payment, kind)["id"] as Long

  protected fun makeDue(payment: PaymentIntent, kind: String = "OUTCOME") {
    observer.update(
      "update finops.payment_recovery set next_eligible_at = '-infinity' where id = ?",
      workId(payment, kind),
    )
  }

  protected fun expire(payment: PaymentIntent) {
    observer.update("update finops.payment_recovery set lease_until = clock_timestamp() where id = ?", workId(payment))
  }

  protected fun dueTime(payment: PaymentIntent): OffsetDateTime = checkNotNull(
    observer.queryForObject(
      "select next_eligible_at from finops.payment_recovery where id = ?",
      { row, _ -> row.getObject(1, OffsetDateTime::class.java) },
      workId(payment),
    ),
  )

  protected fun databaseNow(): OffsetDateTime = checkNotNull(
    observer.queryForObject("select clock_timestamp()", { row, _ -> row.getObject(1, OffsetDateTime::class.java) }),
  )

  protected fun worker(status: RecoveryStatus? = null, apply: Boolean = true, config: RecoverySettings = settings) =
    PaymentRecoveryWorker(recovery, config, status, apply)

  protected fun <T> listen(listener: TransactionExecutionListener, action: () -> T): T {
    val previous = manager.transactionExecutionListeners.toList()
    manager.setTransactionExecutionListeners(previous + listener)
    return try {
      action()
    } finally {
      manager.setTransactionExecutionListeners(previous)
    }
  }
}
