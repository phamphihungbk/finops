# ADR 0002 — Minor units and authoritative journal

Status: Accepted as a Phase 0 baseline. See the [open decisions](../financial-invariants.md#open-decisions-and-deadlines) for Phase 3 review.

Use checked integer minor units with an explicit currency and scale. The fixed precision model gives canonical equality and straightforward database checks. It requires explicit range checks and currency-aware parsing. BigDecimal supports varying precision but requires a deliberate equality, scale, and rounding policy, including care at JSON and PostgreSQL boundaries. Evaluate those differences in the Phase 3.1 exercise.

Use immutable double-entry postings as the source for booked balances. Keep a projection in the same transaction for fast balance checks and reads. Deriving balances on every write simplifies projection maintenance but makes serialization and read cost grow with journal history. A projection requires audit queries and a rebuild path.

A customer liability increases on credit. A customer-facing booked balance uses that normal-balance convention. Available funds additionally exclude active reservations.
