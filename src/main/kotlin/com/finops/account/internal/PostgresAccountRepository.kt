package com.finops.account.internal

import com.finops.account.AccountId
import com.finops.account.CustomerId
import com.finops.shared.Currency
import com.finopsdb.jooq.Tables.ACCOUNT
import com.finopsdb.jooq.tables.records.AccountRecord
import java.time.ZoneOffset
import org.jooq.DSLContext
import org.springframework.stereotype.Repository

@Repository
internal class PostgresAccountRepository(private val db: DSLContext) {
  fun insert(account: Account) {
    db.insertInto(ACCOUNT)
      .set(ACCOUNT.ID, account.id.value)
      .set(ACCOUNT.CUSTOMER_ID, account.customerId.value)
      .set(ACCOUNT.CURRENCY, account.currency.code)
      .set(ACCOUNT.STATUS, account.status.name)
      .set(ACCOUNT.CREATED_AT, account.createdAt.atOffset(ZoneOffset.UTC))
      .set(ACCOUNT.UPDATED_AT, account.updatedAt.atOffset(ZoneOffset.UTC))
      .execute()
  }

  fun find(id: AccountId): Account? = db.selectFrom(ACCOUNT).where(ACCOUNT.ID.eq(id.value)).fetchOne()?.toAccount()

  fun findOwned(id: AccountId, owner: CustomerId): Account? = db.selectFrom(ACCOUNT)
    .where(ACCOUNT.ID.eq(id.value).and(ACCOUNT.CUSTOMER_ID.eq(owner.value)))
    .fetchOne()?.toAccount()

  fun listOwned(owner: CustomerId, offset: Int, limit: Int): List<Account> = db.selectFrom(ACCOUNT)
    .where(ACCOUNT.CUSTOMER_ID.eq(owner.value))
    .orderBy(ACCOUNT.CREATED_AT.desc(), ACCOUNT.ID.desc())
    .limit(limit)
    .offset(offset)
    .fetch { it.toAccount() }

  fun lock(id: AccountId): Account? =
    db.selectFrom(ACCOUNT).where(ACCOUNT.ID.eq(id.value)).forUpdate().fetchOne()?.toAccount()

  fun lockPair(first: AccountId, second: AccountId): List<Account> = db.selectFrom(ACCOUNT)
    .where(ACCOUNT.ID.`in`(first.value, second.value))
    .orderBy(ACCOUNT.ID.asc())
    .forUpdate()
    .fetch { it.toAccount() }

  fun updateState(account: Account) {
    val updated = db.update(ACCOUNT)
      .set(ACCOUNT.STATUS, account.status.name)
      .set(ACCOUNT.UPDATED_AT, account.updatedAt.atOffset(ZoneOffset.UTC))
      .where(ACCOUNT.ID.eq(account.id.value))
      .execute()
    check(updated == 1) { "Locked account update must affect one row" }
  }

  private fun AccountRecord.toAccount(): Account = Account.restore(
    id = AccountId(checkNotNull(id)),
    customerId = CustomerId(checkNotNull(customerId)),
    currency = Currency.fromCode(checkNotNull(currency)),
    status = AccountStatus.valueOf(checkNotNull(status)),
    createdAt = checkNotNull(createdAt).toInstant(),
    updatedAt = checkNotNull(updatedAt).toInstant(),
  )
}
