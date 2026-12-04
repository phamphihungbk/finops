-- Run after V13 as the migration owner for the dedicated non-owning runtime role.
\set ON_ERROR_STOP on
BEGIN;
GRANT USAGE ON SCHEMA finops TO :"runtime_role";
GRANT SELECT ON finops.payment TO :"runtime_role";
GRANT EXECUTE ON FUNCTION finops.create_payment_intent(uuid, uuid, uuid, uuid, text, bigint, text),
  finops.record_payment_observation(uuid, bigint, uuid, text, bigint, text, text, bigint, bigint) TO :"runtime_role";
COMMIT;
