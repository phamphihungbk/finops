package com.finops.account

import java.util.UUID

@JvmInline
value class AccountId(val value: UUID)

@JvmInline
value class CustomerId(val value: UUID)
