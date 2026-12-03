-- Run after V12 as the migration owner. Pass a dedicated non-owning role with no inherited grants.
\set ON_ERROR_STOP on
BEGIN;
GRANT USAGE ON SCHEMA finops_delivery TO :"runtime_role";
GRANT SELECT, INSERT ON finops_delivery.consumer_receipt, finops_delivery.transfer_completion TO :"runtime_role";

GRANT EXECUTE ON FUNCTION finops_delivery.check_quarantine(text, text, text, integer, bigint, bytea, bytea),
  finops_delivery.quarantine_record(text, text, text, text, integer, bigint, bytea, bytea, text) TO :"runtime_role";
GRANT EXECUTE ON FUNCTION finops_delivery.apply_completion(uuid, uuid, timestamptz), finops_delivery.recovery_totals() TO :"runtime_role";
COMMIT;
