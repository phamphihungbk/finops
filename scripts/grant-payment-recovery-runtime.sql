-- Apply after V17 while submissions and reversal confirmation recording are paused.
-- Use a non-owning runtime role that also has the existing Payment and Ledger grants.
\set ON_ERROR_STOP on
BEGIN;
GRANT EXECUTE ON FUNCTION finops.start_recoverable_payment(uuid, uuid, bigint, uuid, uuid, bigint),
  finops.close_payment_dispatch(uuid, uuid),
  finops.claim_payment_recovery(uuid, boolean, boolean, integer, bigint, bigint, bigint),
  finops.read_payment_recovery_claim(bigint, uuid),
  finops.record_recovered_payment_snapshot(bigint, uuid, uuid, text, bigint, text, text, bigint),
  finops.apply_recovered_payment(bigint, uuid), finops.finish_payment_recovery(bigint, uuid, text, integer)
  TO :"runtime_role";
COMMIT;
