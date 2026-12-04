package com.finops.shared

import java.sql.SQLException
import java.util.concurrent.ThreadLocalRandom
import org.springframework.dao.DataAccessException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

private const val MAX_ATTEMPTS = 3
private const val FIRST_BACKOFF_LIMIT_MS = 25L
private val retryableStates = setOf("40P01", "40001")

internal fun Throwable.sqlState(): String? =
  generateSequence(this) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState

internal class RetryingTransaction(
  manager: PlatformTransactionManager,
  name: String = "financial-write",
  private val pause: (Long) -> Unit = { limit -> Thread.sleep(ThreadLocalRandom.current().nextLong(1, limit + 1)) },
) {
  private val transaction = TransactionTemplate(manager).apply {
    setName(name)
    isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
  }

  fun <T : Any> execute(action: () -> T): T = execute(null, {}, action)

  fun <T : Any> execute(refreshState: String?, beforeRetry: (refreshRequired: Boolean) -> Unit, action: () -> T): T {
    var attempt = 1
    while (true) {
      val completion = AttemptCompletion()
      val failure = try {
        return checkNotNull(
          transaction.execute { status ->
            check(status.isNewTransaction) { "A financial write attempt requires its own transaction" }
            TransactionSynchronizationManager.registerSynchronization(completion)
            action()
          },
        )
      } catch (failure: DataAccessException) {
        failure
      } catch (failure: org.jooq.exception.DataAccessException) {
        failure
      } catch (failure: TransactionException) {
        failure
      }

      // A SQLSTATE alone cannot establish that rollback and cleanup finished.
      val state = failure.sqlState()
      val refreshRequired = refreshState != null && state == refreshState
      val retryable = refreshRequired || state in retryableStates
      if (attempt == MAX_ATTEMPTS || !completion.rolledBack || !retryable) {
        throw failure
      }
      if (!refreshRequired) backoff(attempt, failure)
      beforeRetry(refreshRequired)
      attempt++
    }
  }

  private fun backoff(attempt: Int, failure: RuntimeException) {
    try {
      pause(FIRST_BACKOFF_LIMIT_MS * attempt)
    } catch (interrupted: InterruptedException) {
      Thread.currentThread().interrupt()
      failure.addSuppressed(interrupted)
      throw failure
    }
  }

  private class AttemptCompletion : TransactionSynchronization {
    var rolledBack = false
      private set

    override fun afterCompletion(status: Int) {
      rolledBack = status == TransactionSynchronization.STATUS_ROLLED_BACK
    }
  }
}
