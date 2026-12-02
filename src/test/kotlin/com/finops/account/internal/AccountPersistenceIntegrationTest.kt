package com.finops.account.internal

import com.finops.PostgresTestConfiguration
import com.finops.account.AccountEligibility
import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.shared.Currency
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class)
internal class AccountPersistenceIntegrationTest @Autowired constructor(
  private val service: AccountService,
  private val repository: PostgresAccountRepository,
  private val eligibility: AccountEligibility,
  private val jdbc: JdbcTemplate,
  private val transactions: TransactionTemplate,
) {
  @Test
  fun `account records round trip and list only owner rows in stable order`() {
    val owner = newCustomer()
    val other = newCustomer()
    val createdAt = Instant.parse("2026-01-01T10:00:00.123456Z")
    val first = AccountId(UUID(0, 1))
    val second = AccountId(UUID(0, 2))
    repository.insert(Account.open(first, owner, Currency.EUR, createdAt))
    repository.insert(Account.open(second, owner, Currency.EUR, createdAt))
    service.open(other, Currency.EUR)

    val persisted = requireNotNull(service.findOwned(first, owner))
    assertThat(persisted.id).isEqualTo(first)
    assertThat(persisted.customerId).isEqualTo(owner)
    assertThat(persisted.currency).isEqualTo(Currency.EUR)
    assertThat(persisted.createdAt).isEqualTo(createdAt)
    assertThat(persisted.updatedAt).isEqualTo(createdAt)
    assertThat(service.findOwned(first, other)).isNull()
    assertThat(service.listOwned(owner, 0, 2).map { it.id }).containsExactly(second, first)
    assertThat(service.listOwned(owner, 1, 1).map { it.id }).containsExactly(first)
  }

  @Test
  fun `database rejects unsupported currency invalid state and reversed timestamps`() {
    val account = service.open(newCustomer(), Currency.EUR)
    for (assignment in listOf(
      "currency = 'USD'",
      "currency = 'JPY'",
      "currency = 'KWD'",
      "status = 'CLOSED'",
      "updated_at = created_at - interval '1 second'",
    )) {
      assertThatThrownBy { jdbc.update("update finops.account set $assignment where id = ?", account.id.value) }
        .isInstanceOf(DataIntegrityViolationException::class.java)
    }
    assertThat(repository.find(account.id)?.status).isEqualTo(AccountStatus.PENDING)
  }

  @Test
  fun `lifecycle results distinguish missing and invalid accounts and update eligibility`() {
    val account = service.open(newCustomer(), Currency.EUR)
    val missing = AccountId(UUID.randomUUID())
    assertThat(service.transition(missing, AccountAction.ACTIVATE)).isEqualTo(AccountTransitionResult.NotFound)
    assertThat(eligibility.isEligible(missing)).isFalse()
    assertThat(service.transition(account.id, AccountAction.BLOCK)).isEqualTo(AccountTransitionResult.InvalidTransition)
    assertThat(eligibility.isEligible(account.id)).isFalse()

    val active = service.transition(account.id, AccountAction.ACTIVATE) as AccountTransitionResult.Updated
    assertThat(active.account.updatedAt).isAfterOrEqualTo(account.updatedAt)
    assertThat(eligibility.isEligible(account.id)).isTrue()
    service.transition(account.id, AccountAction.BLOCK)
    assertThat(eligibility.isEligible(account.id)).isFalse()
    service.transition(account.id, AccountAction.UNBLOCK)
    assertThat(eligibility.isEligible(account.id)).isTrue()
  }

  @Test
  fun `a lifecycle write rolls back with its enclosing Spring transaction`() {
    val account = service.open(newCustomer(), Currency.EUR)
    transactions.executeWithoutResult {
      assertThat(service.transition(account.id, AccountAction.ACTIVATE)).isInstanceOf(
        AccountTransitionResult.Updated::class.java,
      )
      assertThat(repository.find(account.id)?.status).isEqualTo(AccountStatus.ACTIVE)
      it.setRollbackOnly()
    }
    assertThat(repository.find(account.id)?.status).isEqualTo(AccountStatus.PENDING)
  }

  @Test
  fun `competing activation waits on the row and rechecks committed state`() {
    val account = service.open(newCustomer(), Currency.EUR)
    Executors.newSingleThreadExecutor().use { executor ->
      val locked = CountDownLatch(1)
      val competing = executor.submit<AccountTransitionResult> {
        check(locked.await(5, TimeUnit.SECONDS))
        service.transition(account.id, AccountAction.ACTIVATE)
      }
      transactions.executeWithoutResult {
        checkNotNull(repository.lock(account.id))
        val lockerPid = checkNotNull(jdbc.queryForObject("select pg_backend_pid()", Int::class.javaObjectType))
        locked.countDown()
        awaitBlockedTransaction(lockerPid)
        assertThat(service.transition(account.id, AccountAction.ACTIVATE)).isInstanceOf(
          AccountTransitionResult.Updated::class.java,
        )
      }
      assertThat(competing.get(5, TimeUnit.SECONDS)).isEqualTo(AccountTransitionResult.InvalidTransition)
    }
    assertThat(repository.find(account.id)?.status).isEqualTo(AccountStatus.ACTIVE)
  }

  private fun awaitBlockedTransaction(lockerPid: Int) {
    // The calling transaction holds the lock, so inspect PostgreSQL through a separate transaction.
    val observer = TransactionTemplate(checkNotNull(transactions.transactionManager)).apply {
      propagationBehavior = TransactionTemplate.PROPAGATION_REQUIRES_NEW
    }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (System.nanoTime() < deadline) {
      val blocked = observer.execute {
        jdbc.queryForObject(
          "select exists (select 1 from pg_stat_activity where ? = any(pg_blocking_pids(pid)))",
          Boolean::class.javaObjectType,
          lockerPid,
        )
      }
      if (blocked == true) return
      Thread.sleep(25)
    }
    error("Expected the competing transaction to wait for the account row lock")
  }

  private fun newCustomer() = CustomerId(UUID.randomUUID())
}
