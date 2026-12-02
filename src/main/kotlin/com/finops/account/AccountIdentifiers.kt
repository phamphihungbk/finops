package com.finops.account

import java.util.UUID

@JvmInline
value class AccountId(val value: UUID)

@JvmInline
value class CustomerId(val value: UUID) {
  companion object {
    fun fromSubject(subject: String?): CustomerId? {
      val id = subject?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return null
      return if (id.toString().equals(subject, ignoreCase = true)) CustomerId(id) else null
    }
  }
}
