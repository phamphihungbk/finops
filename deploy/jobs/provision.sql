\set ON_ERROR_STOP on
\getenv migration_password MIGRATION_PASSWORD
\getenv runtime_password RUNTIME_PASSWORD
\getenv completion_password COMPLETION_PASSWORD
\getenv notifications_password NOTIFICATIONS_PASSWORD
BEGIN;
SELECT format('CREATE ROLE %I NOLOGIN', name)
FROM unnest(ARRAY['finops_migration', 'finops_runtime', 'finops_completion', 'finops_notifications',
  'finops_event_replay', 'finops_event_release', 'finops_event_diagnostics', 'finops_notification_replay',
  'finops_notification_diagnostics', 'finops_policy_admin', 'finops_key_admin', 'finops_activation_admin']) AS roles(name)
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = name) \gexec
ALTER ROLE finops_migration LOGIN PASSWORD :'migration_password';
ALTER ROLE finops_runtime LOGIN PASSWORD :'runtime_password';
ALTER ROLE finops_completion LOGIN PASSWORD :'completion_password';
ALTER ROLE finops_notifications LOGIN PASSWORD :'notifications_password';
GRANT CREATE ON DATABASE finops TO finops_migration;
COMMIT;
