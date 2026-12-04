-- Run after V21 as the migration owner. Use separate non-owning roles and authenticated logins.
\set ON_ERROR_STOP on
BEGIN;
GRANT USAGE ON SCHEMA finops_notifications TO :"runtime_role", :"replay_role", :"diagnostic_role";
GRANT EXECUTE ON FUNCTION finops_notifications.apply_notification(uuid, uuid, timestamptz),
  finops_notifications.check_quarantine(text, text, text, integer, bigint, bytea, bytea),
  finops_notifications.quarantine_record(text, text, text, text, integer, bigint, bytea, bytea, text),
  finops_notifications.recovery_totals() TO :"runtime_role";
GRANT EXECUTE ON FUNCTION finops_notifications.begin_replay(bigint, text),
  finops_notifications.replay_record(uuid), finops_notifications.commit_replay(uuid, uuid, uuid, timestamptz),
  finops_notifications.fail_replay(uuid) TO :"replay_role";
GRANT SELECT ON finops_notifications.quarantine_status, finops_notifications.replay_status TO :"diagnostic_role";
COMMIT;
