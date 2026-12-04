package com.finops.payment

import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.account.internal.AccountAction
import com.finops.shared.Currency
import com.finops.shared.Money
import com.finops.transfer.invariants.SnapshotReader
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping

internal class PaymentIntentIntegrationTest : PaymentFixture() {
  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  private lateinit var routes: RequestMappingHandlerMapping

  @Test
  fun `active owner commits an exact intent with separate IDs and no financial effect`() {
    val source = source()
    accounts.transition(source, AccountAction.ACTIVATE)
    val financial = SnapshotReader(observerSource)
    val before = financial.capture()
    val accountRows = observer.queryForList("select * from finops.account order by id")
    val outboxRows = observer.queryForList("select * from finops.outbox_event order by event_id")
    val payment = created(source)
    assertThat(payment.id.value).isNotEqualTo(payment.providerRequestId.value)
    assertThat(payment.initiatingCustomer).isEqualTo(actor)
    assertThat(payment.sourceAccount).isEqualTo(source)
    assertThat(payment.intent).isEqualTo(ProviderIntent(beneficiary, amount))
    assertThat(payment.lifecycle).isEqualTo(PaymentLifecycle.CREATED)
    assertThat(payment.version).isZero()
    assertThat(payment.providerEvidence).isNull()
    assertThat(payment.latestAmbiguity).isNull()
    assertThat(payment.updatedAt).isEqualTo(payment.createdAt)
    assertThat(repository.find(payment.id)).isEqualTo(payment)
    assertThat(row(payment.id)).containsEntry("amount_minor", 425L)
    assertThat(financial.capture()).isEqualTo(before)
    assertThat(observer.queryForList("select * from finops.account order by id")).isEqualTo(accountRows)
    assertThat(observer.queryForList("select * from finops.outbox_event order by event_id")).isEqualTo(outboxRows)
    assertThat(routes.handlerMethods.values).noneMatch { it.beanType.packageName.startsWith("com.finops.payment") }
  }

  @Test
  fun `owned pending and blocked accounts can create intents without authorizing debit`() {
    val pending = source()
    val blocked = source()
    accounts.transition(blocked, AccountAction.ACTIVATE)
    accounts.transition(blocked, AccountAction.BLOCK)
    assertThat(created(pending).lifecycle).isEqualTo(PaymentLifecycle.CREATED)
    assertThat(created(blocked).lifecycle).isEqualTo(PaymentLifecycle.CREATED)
  }

  @Test
  fun `invalid creation leaves no intent and hides a foreign source`() {
    val owned = source()
    val foreign = accounts.open(CustomerId(UUID.randomUUID()), Currency.EUR).id
    val before = observer.queryForObject("select count(*) from finops.payment", Long::class.java)
    assertThat(
      payments.create(actor, foreign, beneficiary, amount),
    ).isEqualTo(PaymentCreation.Rejection.SOURCE_UNAVAILABLE)
    assertThat(payments.create(actor, AccountId(UUID.randomUUID()), beneficiary, amount))
      .isEqualTo(PaymentCreation.Rejection.SOURCE_UNAVAILABLE)
    assertThat(payments.create(actor, owned, beneficiary, Money.of("1", Currency.JPY)))
      .isEqualTo(PaymentCreation.Rejection.CURRENCY_MISMATCH)
    for (minor in listOf(0L, -1L)) {
      assertThat(payments.create(actor, owned, beneficiary, Money.ofMinorUnits(minor, Currency.EUR)))
        .isEqualTo(PaymentCreation.Rejection.INVALID_AMOUNT)
    }
    for (invalid in listOf("", " \t\n", "bad\u0000reference")) {
      assertThat(
        payments.create(actor, owned, invalid, amount),
      ).isEqualTo(PaymentCreation.Rejection.INVALID_BENEFICIARY)
    }
    assertThat(observer.queryForObject("select count(*) from finops.payment", Long::class.java)).isEqualTo(before)
  }
}
