-- Run as the migration owner after pausing and draining financial writers.
\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL READ COMMITTED;
SET LOCAL lock_timeout = '5s';
LOCK TABLE finops.journal_entry, finops.ledger_account, finops.ledger_posting,
  finops.ledger_account_balance IN SHARE ROW EXCLUSIVE MODE;

INSERT INTO finops.ledger_account_balance AS b (ledger_account_id, booked_minor, updated_at)
SELECT ledger_account_id, finops.checked_booked_minor(expected_minor, purpose), statement_timestamp()
FROM finops.ledger_balance_reconstruction
ON CONFLICT (ledger_account_id) DO UPDATE
SET booked_minor = EXCLUDED.booked_minor, updated_at = EXCLUDED.updated_at
WHERE b.booked_minor IS DISTINCT FROM EXCLUDED.booked_minor;
COMMIT;
