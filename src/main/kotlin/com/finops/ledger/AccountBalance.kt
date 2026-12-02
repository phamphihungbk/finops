package com.finops.ledger

import com.finops.account.AccountId
import com.finops.shared.Money

class AccountBalance(val accountId: AccountId, val booked: Money) {
  init {
    require(!booked.isNegative) { "Customer booked balance must not be negative" }
  }

  // Holds are introduced separately in the reservation phase.
  val available: Money get() = booked
}
