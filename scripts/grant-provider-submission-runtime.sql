-- Apply as the migration owner after V15.
\set ON_ERROR_STOP on
BEGIN;
GRANT EXECUTE ON FUNCTION finops.start_payment_submission(uuid, uuid, bigint, uuid, uuid),
  finops.allocate_payment_attempt(uuid, uuid, uuid, bigint),
  finops.record_current_payment_observation(uuid, uuid, text, bigint, text, text, bigint, bigint) TO :"runtime_role";
COMMIT;
