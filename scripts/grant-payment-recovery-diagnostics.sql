-- Apply after V17 to a dedicated read-only diagnostics role.
\set ON_ERROR_STOP on
BEGIN;
GRANT USAGE ON SCHEMA finops TO :"diagnostics_role";
GRANT SELECT ON finops.payment_recovery_diagnostics TO :"diagnostics_role";
COMMIT;
