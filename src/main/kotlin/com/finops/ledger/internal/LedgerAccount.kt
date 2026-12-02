package com.finops.ledger.internal

import com.finops.account.AccountId
import com.finops.ledger.LedgerAccountId
import com.finops.ledger.PostingDirection
import com.finops.shared.Currency
import java.time.Instant

internal enum class LedgerAccountClassification(val normalSide: PostingDirection) {
  ASSET(PostingDirection.DEBIT),
  LIABILITY(PostingDirection.CREDIT),
}

internal enum class LedgerAccountPurpose(val classification: LedgerAccountClassification) {
  SIMULATED_CASH(LedgerAccountClassification.ASSET),
  CUSTOMER_DEPOSIT(LedgerAccountClassification.LIABILITY),
}

internal class LedgerAccount(
  val id: LedgerAccountId,
  val purpose: LedgerAccountPurpose,
  val currency: Currency,
  val customerAccountId: AccountId?,
  val createdAt: Instant,
) {
  init {
    require((purpose == LedgerAccountPurpose.CUSTOMER_DEPOSIT) == (customerAccountId != null)) {
      "Ledger account purpose and customer association disagree"
    }
  }

  val classification: LedgerAccountClassification get() = purpose.classification
  val code: String get() = when (purpose) {
    LedgerAccountPurpose.SIMULATED_CASH -> "SIM_CASH_${currency.code}"
    LedgerAccountPurpose.CUSTOMER_DEPOSIT -> "CUSTOMER_DEPOSIT_${checkNotNull(customerAccountId).value}"
  }
}
