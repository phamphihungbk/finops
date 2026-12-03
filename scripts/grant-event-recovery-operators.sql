-- Run after V12. Grant these group roles to individual authenticated PostgreSQL login roles.
\set ON_ERROR_STOP on
BEGIN;
GRANT USAGE ON SCHEMA finops_delivery TO :"replay_role", :"diagnostic_role";
GRANT USAGE ON SCHEMA finops TO :"release_role", :"diagnostic_role";
GRANT EXECUTE ON FUNCTION finops_delivery.begin_replay(bigint, text), finops_delivery.replay_record(uuid),
  finops_delivery.commit_replay(uuid, uuid, uuid, timestamptz), finops_delivery.fail_replay(uuid) TO :"replay_role";
GRANT EXECUTE ON FUNCTION finops.release_outbox_event(uuid, text) TO :"release_role";
GRANT SELECT ON finops.outbox_recovery_status, finops.outbox_release_audit,
  finops_delivery.quarantine_status, finops_delivery.replay_audit TO :"diagnostic_role";
COMMIT;
