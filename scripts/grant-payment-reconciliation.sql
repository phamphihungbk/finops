\set ON_ERROR_STOP on
BEGIN;
GRANT USAGE ON SCHEMA finops_reconciliation TO
  :"inspect_role", :"execute_role", :"disposition_role", :"requeue_role", :"verifier_role";
GRANT SELECT ON finops_reconciliation.run_status, finops_reconciliation.finding_status,
  finops_reconciliation.work_status, finops_reconciliation.audit_status, finops_reconciliation.coverage_gap,
  finops_reconciliation.finding_transition TO :"inspect_role";
GRANT EXECUTE ON FUNCTION finops_reconciliation.open_run(uuid, timestamptz, timestamptz),
  finops_reconciliation.read_run(uuid), finops_reconciliation.save_manifest(uuid, jsonb),
  finops_reconciliation.save_page(uuid, text, text, jsonb),
  finops_reconciliation.record_gap(uuid, text, text, boolean),
  finops_reconciliation.freeze_internal(uuid, integer), finops_reconciliation.publish(uuid, jsonb)
  TO :"execute_role";
GRANT EXECUTE ON FUNCTION finops_reconciliation.disposition(uuid, text, text, bigint, bigint, text, text)
  TO :"disposition_role";
GRANT EXECUTE ON FUNCTION finops_reconciliation.requeue(uuid, bigint, bigint, text, text, uuid, boolean, boolean),
  finops_reconciliation.prior_requeue(uuid, bigint, bigint, text, text),
  finops_reconciliation.requeue_candidate(bigint) TO :"requeue_role";
GRANT EXECUTE ON FUNCTION finops_reconciliation.attest_pin(uuid, uuid, bigint, text) TO :"verifier_role";
COMMIT;
