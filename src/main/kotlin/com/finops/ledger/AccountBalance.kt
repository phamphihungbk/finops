package com.finops.ledger

import com.finops.account.AccountId
import com.finops.shared.Money

class AccountBalance(val accountId: AccountId, val booked: Money, val available: Money = booked) {
  init {
    require(!booked.isNegative) { "Customer booked balance must not be negative" }
    require(
      available.currency == booked.currency && !available.isNegative && available.minorUnits <= booked.minorUnits,
    ) {
      "Customer available balance must be between zero and booked"
    }
  }
}
