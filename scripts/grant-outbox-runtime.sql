-- Run as the migration owner after V8, in addition to the prior runtime grant scripts.
-- Pass the pre-created non-owning role with psql -v runtime_role=your_role.
\set ON_ERROR_STOP on
BEGIN;
GRANT INSERT (event_id, event_type, schema_version, transfer_id, occurred_at) ON finops.outbox_event TO :"runtime_role";
GRANT EXECUTE ON FUNCTION finops.claim_outbox_events(integer, integer),
  finops.acknowledge_outbox_event(uuid, uuid) TO :"runtime_role";
COMMIT;
