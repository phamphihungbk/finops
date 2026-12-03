-- Run as migration owner after V10 with the existing financial runtime role.
\set ON_ERROR_STOP on
BEGIN;
GRANT EXECUTE ON FUNCTION finops.claim_outbox_events(integer, integer, integer, integer, integer),
  finops.park_outbox_event(uuid, uuid, text), finops.outbox_backlog() TO :"runtime_role";
COMMIT;
