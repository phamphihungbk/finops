-- Apply as the migration owner after V14 and before resuming financial writes.
\set ON_ERROR_STOP on
BEGIN;
GRANT USAGE ON SCHEMA finops TO :"runtime_role";
GRANT SELECT ON finops.ledger_hold TO :"runtime_role";
GRANT EXECUTE ON FUNCTION finops.change_balance_reservation(uuid, uuid, bigint, text) TO :"runtime_role";
COMMIT;
