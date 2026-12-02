package com.finops.transfer

import com.finops.transfer.internal.TransferTransaction
import java.sql.SQLException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus

class TransferTransactionTest {
  @Test
  fun `rollback failure cannot authorize retry even when SQL state is retryable`() {
    val rollbackFailure = DataAccessResourceFailureException("Rollback failure", SQLException("Test failure", "40001"))
    val manager = object : AbstractPlatformTransactionManager() {
      override fun doGetTransaction(): Any = Any()

      override fun doBegin(transaction: Any, definition: TransactionDefinition) = Unit

      override fun doCommit(status: DefaultTransactionStatus) = error("Commit must not run")

      override fun doRollback(status: DefaultTransactionStatus) = throw rollbackFailure
    }
    val transactions = TransferTransaction(manager) { error("Retry must not run") }
    val actual = catchThrowable {
      transactions.execute { throw DataAccessResourceFailureException("Original failure") }
    }
    assertThat(actual).isSameAs(rollbackFailure)
  }
}
