\set ON_ERROR_STOP on
BEGIN;
GRANT USAGE ON SCHEMA finops_risk TO :"runtime_role", :"policy_admin", :"key_admin", :"activation_admin";
GRANT EXECUTE ON FUNCTION finops_risk.is_active(), finops_risk.approval_expired(bigint),
  finops_risk.authorize(text, uuid, jsonb) TO :"runtime_role";
GRANT EXECUTE ON FUNCTION finops_risk.set_policy(text, bigint, bigint) TO :"policy_admin";
GRANT SELECT ON finops_risk.policy_head, finops_risk.policy_version TO :"policy_admin";
GRANT EXECUTE ON FUNCTION finops_risk.provision_key(uuid, bytea),
  finops_risk.change_key(uuid, boolean, timestamptz), finops_risk.set_approval_rules(integer, integer) TO :"key_admin";
GRANT SELECT ON finops_risk.key_audit TO :"key_admin";
GRANT EXECUTE ON FUNCTION finops_risk.set_activation(timestamptz, boolean) TO :"activation_admin";
GRANT SELECT ON finops_risk.activation, finops_risk.activation_audit TO :"activation_admin";
COMMIT;
