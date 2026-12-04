-- Apply as the migration owner after all serving instances support the new journal classifications.
\set ON_ERROR_STOP on
BEGIN;
GRANT EXECUTE ON FUNCTION finops.apply_payment_outcome(uuid, uuid, bigint, bigint),
  finops.apply_payment_reversal(uuid, uuid, bigint),
  finops.record_payment_reversal_confirmation(uuid, uuid, uuid, uuid, bigint, text) TO :"runtime_role";
COMMIT;
