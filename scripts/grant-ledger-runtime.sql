-- Run as the migration owner after V5 against a dedicated runtime role.
-- Pass the pre-created role with psql -v runtime_role=your_role.
\set ON_ERROR_STOP on
BEGIN;
GRANT USAGE ON SCHEMA finops TO :"runtime_role";
GRANT SELECT, INSERT ON finops.account TO :"runtime_role";
GRANT UPDATE (status, updated_at) ON finops.account TO :"runtime_role";
GRANT SELECT, INSERT ON finops.ledger_account, finops.journal_entry, finops.ledger_posting TO :"runtime_role";
GRANT UPDATE (sealed) ON finops.journal_entry TO :"runtime_role";
GRANT SELECT ON finops.ledger_account_balance TO :"runtime_role";
GRANT SELECT, INSERT ON finops.transfer TO :"runtime_role";
GRANT EXECUTE ON FUNCTION finops.lock_transfer_balances(uuid, uuid) TO :"runtime_role";
COMMIT;
