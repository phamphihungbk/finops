-- Run as the migration owner after V7, in addition to grant-ledger-runtime.sql.
-- Pass the pre-created role with psql -v runtime_role=your_role.
\set ON_ERROR_STOP on
GRANT SELECT, INSERT ON finops.transfer_reversal TO :"runtime_role";
