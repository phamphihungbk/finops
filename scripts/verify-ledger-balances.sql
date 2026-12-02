-- Run as the migration owner. An empty result means projections agree with sealed history.
SELECT h.ledger_account_id, h.expected_minor, b.booked_minor
FROM finops.ledger_balance_reconstruction h
LEFT JOIN finops.ledger_account_balance b USING (ledger_account_id)
WHERE b.booked_minor IS DISTINCT FROM h.expected_minor
ORDER BY h.ledger_account_id;
