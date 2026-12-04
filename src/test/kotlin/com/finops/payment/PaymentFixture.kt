package com.finops.payment

import com.finops.PostgresTestConfiguration
import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.account.internal.AccountAction
import com.finops.account.internal.AccountService
import com.finops.ledger.FundingResult
import com.finops.ledger.LedgerService
import com.finops.payment.internal.PaymentTransitions
import com.finops.payment.internal.PostgresPaymentRepository
import com.finops.shared.Currency
import com.finops.shared.Money
import java.sql.DriverManager
import java.util.UUID
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest
@ActiveProfiles("test")
@Import(PostgresTestConfiguration::class)
internal abstract class PaymentFixture {
  @Autowired protected lateinit var jdbc: JdbcTemplate

  @Autowired protected lateinit var tx: TransactionTemplate

  @Autowired protected lateinit var accounts: AccountService

  @Autowired protected lateinit var payments: PaymentService

  @Autowired protected lateinit var ledger: LedgerService

  @Autowired protected lateinit var repository: PostgresPaymentRepository

  @Autowired protected lateinit var transitions: PaymentTransitions

  @Autowired private lateinit var connection: JdbcConnectionDetails

  protected val actor = CustomerId(UUID.randomUUID())
  protected val amount = Money.of("4.25", Currency.EUR)
  protected val beneficiary = " synthetic-Beneficiary "
  protected val observerSource by lazy {
    DriverManagerDataSource(connection.jdbcUrl, connection.username, connection.password)
  }
  protected val observer by lazy { JdbcTemplate(observerSource) }

  protected fun source() = accounts.open(actor, Currency.EUR).id

  protected fun created(source: AccountId = source(), requested: Money = amount): PaymentIntent =
    (payments.create(actor, source, beneficiary, requested) as PaymentCreation.Created).payment

  protected fun funded(minor: Long, account: AccountId = source()): AccountId {
    accounts.transition(account, AccountAction.ACTIVATE)
    check(ledger.fund(account, Money.ofMinorUnits(minor, Currency.EUR), UUID.randomUUID()) is FundingResult.Posted)
    return account
  }

  protected fun submitted(): PaymentIntent {
    val payment = created(funded(amount.minorUnits))
    // Preserve the evidence tests' starting version. Submission remains a privileged fixture.
    tx.executeWithoutResult {
      jdbc.update(
        """
        insert into finops.ledger_hold
          (payment_id, ledger_account_id, currency, amount_minor, status, created_at, updated_at)
        select ?, id, currency, ?, 'ACTIVE', now(), now()
        from finops.ledger_account where customer_account_id = ?
        """.trimIndent(),
        payment.id.value,
        amount.minorUnits,
        payment.sourceAccount.value,
      )
      jdbc.update(
        "update finops.payment set lifecycle = 'SUBMISSION_STARTED', simulator_instance_id = gen_random_uuid(), " +
          "submission_fence_hash = sha256(uuid_send(gen_random_uuid())), submission_attempt = 3 where id = ?",
        payment.id.value,
      )
    }
    return checkNotNull(repository.find(payment.id))
  }

  protected fun evidence(payment: PaymentIntent, revision: Long, outcome: ProviderOutcome) =
    PaymentObservation.Snapshot(payment.providerRequestId, revision, payment.intent, outcome)

  protected fun row(id: PaymentId) = observer.queryForMap("select * from finops.payment where id = ?", id.value)
    .mapValues { (_, value) -> if (value is ByteArray) java.util.HexFormat.of().formatHex(value) else value }

  protected fun independentConnection() = DriverManager.getConnection(
    connection.jdbcUrl,
    connection.username,
    connection.password,
  )
}
