#!/bin/sh
set -eu
run() { psql -X -v ON_ERROR_STOP=1 "$@"; }
for file in ledger outbox outbox-recovery; do
  run -v runtime_role=finops_runtime -f "/release/grant-$file-runtime.sql"
done
# Transfer admission reads active holds. The baseline does not reserve payment funds.
run -c 'GRANT SELECT ON finops.ledger_hold TO finops_runtime'
run -v runtime_role=finops_runtime -v policy_admin=finops_policy_admin \
  -v key_admin=finops_key_admin -v activation_admin=finops_activation_admin -f /release/grant-risk-runtime.sql
run -v runtime_role=finops_completion -f /release/grant-transfer-completion-runtime.sql
run -v replay_role=finops_event_replay -v release_role=finops_event_release \
  -v diagnostic_role=finops_event_diagnostics -f /release/grant-event-recovery-operators.sql
run -v runtime_role=finops_notifications -v replay_role=finops_notification_replay \
  -v diagnostic_role=finops_notification_diagnostics -f /release/grant-notifications.sql
