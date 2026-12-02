package com.finops.ledger

import java.util.UUID

@JvmInline
value class LedgerAccountId(val value: UUID)

@JvmInline
value class JournalEntryId(val value: UUID)
