CREATE TABLE finops_reconciliation.operator_case (
  kind text NOT NULL CHECK (kind IN ('FINDING', 'WORK')),
  target bigint NOT NULL,
  revision bigint NOT NULL DEFAULT 0,
  disposition text,
  PRIMARY KEY (kind, target)
);
CREATE TABLE finops_reconciliation.operator_audit (
  command uuid PRIMARY KEY,
  actor name NOT NULL,
  action text NOT NULL,
  kind text NOT NULL,
  target bigint NOT NULL,
  expected bigint NOT NULL,
  reason text NOT NULL,
  evidence text NOT NULL,
  result text NOT NULL,
  happened_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE finops_reconciliation.recovery_release (
  command uuid PRIMARY KEY REFERENCES finops_reconciliation.operator_audit(command) DEFERRABLE INITIALLY DEFERRED,
  work_id bigint NOT NULL REFERENCES finops.payment_recovery(id),
  prior_attempts integer NOT NULL,
  prior_reason text NOT NULL,
  released_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE finops_reconciliation.pin_attestation (
  token uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  instance uuid NOT NULL,
  request_id uuid,
  revision bigint,
  outcome text,
  expires timestamptz NOT NULL DEFAULT clock_timestamp() + interval '30 seconds'
);

CREATE FUNCTION finops_reconciliation.attest_pin(pin uuid, request uuid, observed_revision bigint, observed_outcome text)
RETURNS uuid LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  INSERT INTO finops_reconciliation.pin_attestation(instance, request_id, revision, outcome)
    VALUES (pin, request, observed_revision, observed_outcome) RETURNING token
$$;

CREATE FUNCTION finops_reconciliation.requeue_candidate(work_id bigint) RETURNS TABLE(instance uuid, needs_status boolean, conflict boolean, request_id uuid,
  beneficiary text, amount_minor bigint, currency text)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT p.simulator_instance_id,
    w.kind = 'OUTCOME' AND coalesce(p.provider_outcome NOT IN ('SUCCEEDED', 'REJECTED'), true),
    w.reason = 'EVIDENCE_CONFLICT', p.provider_request_id, p.beneficiary_reference, p.amount_minor, p.currency::text
  FROM finops.payment_recovery w JOIN finops.payment p ON p.id = w.payment_id WHERE w.id = work_id
$$;

CREATE FUNCTION finops_reconciliation.release_work(
  cmd uuid, work_id bigint, attestation uuid, apply_enabled boolean, status_enabled boolean
) RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  job finops.payment_recovery%ROWTYPE;
  intent finops.payment%ROWTYPE;
  local_apply boolean;
BEGIN
  SELECT * INTO job FROM finops.payment_recovery WHERE id = work_id;
  IF NOT FOUND THEN RETURN 'NOT_FOUND'; END IF;
  SELECT * INTO STRICT intent FROM finops.payment WHERE id = job.payment_id FOR NO KEY UPDATE;
  SELECT * INTO STRICT job FROM finops.payment_recovery WHERE id = work_id FOR UPDATE;
  IF finops.payment_recovery_resolved(job.payment_id, job.kind) THEN
    RETURN 'EFFECT_ALREADY_COMMITTED';
  END IF;
  IF job.state <> 'RECONCILIATION' OR job.claim_token IS NOT NULL OR job.dispatch_until > clock_timestamp() THEN
    RETURN 'NOT_PARKED';
  END IF;
  IF job.reason = 'EVIDENCE_CONFLICT' THEN
    IF status_enabled IS DISTINCT FROM true OR NOT EXISTS (
      SELECT 1 FROM finops_reconciliation.pin_attestation a WHERE a.token = attestation
        AND a.instance = intent.simulator_instance_id AND a.request_id = intent.provider_request_id
        AND a.revision = intent.provider_revision AND a.outcome = intent.provider_outcome
        AND a.expires > clock_timestamp()
    ) THEN RETURN 'UNEXPLAINED_CONFLICT'; END IF;
  END IF;
  local_apply := job.kind = 'REVERSAL' OR coalesce(intent.provider_outcome IN ('SUCCEEDED', 'REJECTED'), false);
  IF local_apply THEN
    IF apply_enabled IS DISTINCT FROM true THEN RETURN 'APPLY_DISABLED'; END IF;
    IF job.kind = 'REVERSAL' AND NOT EXISTS (
      SELECT 1 FROM finops.payment_reversal_confirmation WHERE payment_id = job.payment_id
    ) THEN RETURN 'NO_CONFIRMED_EVIDENCE'; END IF;
  ELSE
    IF status_enabled IS DISTINCT FROM true THEN RETURN 'STATUS_DISABLED'; END IF;
    DELETE FROM finops_reconciliation.pin_attestation WHERE token = attestation
      AND instance = intent.simulator_instance_id AND expires > clock_timestamp();
    IF NOT FOUND THEN RETURN 'ORIGINAL_PIN_UNAVAILABLE'; END IF;
  END IF;

  IF local_apply AND job.reason = 'EVIDENCE_CONFLICT' THEN
    DELETE FROM finops_reconciliation.pin_attestation WHERE token = attestation
      AND request_id = intent.provider_request_id AND expires > clock_timestamp();
    IF NOT FOUND THEN RETURN 'UNEXPLAINED_CONFLICT'; END IF;
  END IF;

  INSERT INTO finops_reconciliation.recovery_release(command, work_id, prior_attempts, prior_reason)
    VALUES (cmd, work_id, job.attempts, job.reason);
  UPDATE finops.payment_recovery SET state = 'READY', attempts = 0, reason = NULL, next_eligible_at = clock_timestamp()
    WHERE id = work_id;
  RETURN 'REQUEUED';
END
$$;

CREATE FUNCTION finops_reconciliation.operator_command(
  cmd uuid, operation text, case_kind text, target_id bigint, expected_revision bigint,
  rationale text, reference text, attestation uuid, apply_enabled boolean, status_enabled boolean
) RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  saved finops_reconciliation.operator_audit%ROWTYPE;
  current_revision bigint;
  target_payment uuid;
  answer text;
BEGIN
  IF cmd IS NULL OR target_id IS NULL OR expected_revision IS NULL OR expected_revision < 0
    OR coalesce(length(btrim(rationale)), 0) NOT BETWEEN 1 AND 1000
    OR coalesce(length(btrim(reference)), 0) NOT BETWEEN 1 AND 500
    OR case_kind IS NULL OR operation IS NULL
    OR case_kind NOT IN ('FINDING', 'WORK') OR operation NOT IN ('ACKNOWLEDGED', 'ESCALATED', 'REQUEUE') THEN
    RAISE EXCEPTION 'Invalid reconciliation command' USING ERRCODE = '22023';
  END IF;
  PERFORM pg_advisory_xact_lock(hashtextextended(cmd::text, 62));
  SELECT * INTO saved FROM finops_reconciliation.operator_audit WHERE command = cmd;
  IF FOUND THEN
    IF (saved.actor, saved.action, saved.kind, saved.target, saved.expected, saved.reason, saved.evidence)
      IS DISTINCT FROM (session_user::name, operation, case_kind, target_id, expected_revision, rationale, reference)
    THEN RETURN 'COMMAND_CONFLICT'; END IF;
    RETURN saved.result;
  END IF;

  IF case_kind = 'WORK' THEN
    SELECT payment_id INTO target_payment FROM finops.payment_recovery WHERE id = target_id;
    PERFORM 1 FROM finops.payment WHERE id = target_payment FOR NO KEY UPDATE;
    PERFORM 1 FROM finops.payment_recovery WHERE id = target_id FOR UPDATE;
  ELSE
    PERFORM 1 FROM finops_reconciliation.finding WHERE id = target_id FOR UPDATE;
  END IF;
  IF NOT FOUND THEN
    answer := 'NOT_FOUND';
  ELSE
    INSERT INTO finops_reconciliation.operator_case(kind, target) VALUES (case_kind, target_id) ON CONFLICT DO NOTHING;
    SELECT revision INTO current_revision FROM finops_reconciliation.operator_case
      WHERE kind = case_kind AND target = target_id FOR UPDATE;
    IF current_revision <> expected_revision THEN
      answer := 'STALE_CASE';
    ELSIF operation = 'REQUEUE' THEN
      answer := finops_reconciliation.release_work(cmd, target_id, attestation, apply_enabled, status_enabled);
    ELSE
      answer := operation;
    END IF;
    IF answer IN ('REQUEUED', 'ACKNOWLEDGED', 'ESCALATED', 'EFFECT_ALREADY_COMMITTED') THEN
      UPDATE finops_reconciliation.operator_case SET revision = revision + 1,
        disposition = CASE WHEN operation <> 'REQUEUE' THEN operation ELSE disposition END
        WHERE kind = case_kind AND target = target_id;
    END IF;
  END IF;
  INSERT INTO finops_reconciliation.operator_audit(command, actor, action, kind, target, expected, reason, evidence, result)
    VALUES (cmd, session_user, operation, case_kind, target_id, expected_revision, rationale, reference, answer);
  RETURN answer;
END
$$;

CREATE FUNCTION finops_reconciliation.disposition(
  cmd uuid, disposition text, case_kind text, target_id bigint, expected_revision bigint, rationale text, reference text
) RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  IF disposition IS NULL OR disposition NOT IN ('ACKNOWLEDGED', 'ESCALATED') THEN
    RAISE EXCEPTION 'Invalid disposition' USING ERRCODE = '22023';
  END IF;
  RETURN finops_reconciliation.operator_command(
    cmd, disposition, case_kind, target_id, expected_revision, rationale, reference, NULL, false, false
  );
END
$$;

-- Check for a saved command before the CLI attempts to contact the verifier or provider.
CREATE FUNCTION finops_reconciliation.prior_requeue(
  cmd uuid, work_id bigint, expected_revision bigint, rationale text, reference text
) RETURNS text LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT CASE WHEN (a.actor, a.action, a.kind, a.target, a.expected, a.reason, a.evidence)
    IS NOT DISTINCT FROM (session_user::name, 'REQUEUE'::text, 'WORK'::text, work_id, expected_revision, rationale, reference)
    THEN a.result ELSE 'COMMAND_CONFLICT' END
  FROM finops_reconciliation.operator_audit a WHERE a.command = cmd
$$;

CREATE FUNCTION finops_reconciliation.requeue(
  cmd uuid, work_id bigint, expected_revision bigint, rationale text, reference text,
  attestation uuid, apply_enabled boolean, status_enabled boolean
) RETURNS text LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT finops_reconciliation.operator_command(cmd, 'REQUEUE', 'WORK', work_id, expected_revision,
    rationale, reference, attestation, apply_enabled, status_enabled)
$$;

-- Established operator cases advance when fresh evidence changes their target state.
CREATE FUNCTION finops_reconciliation.advance_case_revision() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  INSERT INTO finops_reconciliation.operator_case AS c(kind, target) VALUES (TG_ARGV[0], NEW.id)
    ON CONFLICT (kind, target) DO UPDATE SET revision = c.revision + 1;
  RETURN NULL;
END
$$;
CREATE TRIGGER reconciliation_new_finding_case AFTER INSERT ON finops_reconciliation.finding
FOR EACH ROW EXECUTE FUNCTION finops_reconciliation.advance_case_revision('FINDING');
CREATE TRIGGER reconciliation_finding_case_revision AFTER UPDATE OF state ON finops_reconciliation.finding
FOR EACH ROW WHEN (OLD.state IS DISTINCT FROM NEW.state)
EXECUTE FUNCTION finops_reconciliation.advance_case_revision('FINDING');
CREATE TRIGGER reconciliation_returned_work_revision AFTER UPDATE OF state ON finops.payment_recovery
FOR EACH ROW WHEN (OLD.state IS DISTINCT FROM NEW.state AND NEW.state = 'RECONCILIATION')
EXECUTE FUNCTION finops_reconciliation.advance_case_revision('WORK');

INSERT INTO finops_reconciliation.operator_case(kind, target)
  SELECT 'WORK', id FROM finops.payment_recovery WHERE state = 'RECONCILIATION';

CREATE VIEW finops_reconciliation.run_status AS
SELECT id, actor, instance, window_start, window_end, stage, (manifest->>'capturedAt')::timestamptz AS provider_at,
  (manifest->>'snapshot')::uuid AS snapshot,
  (manifest->'covered'->>'start')::timestamptz AS covered_start,
  (manifest->'covered'->>'end')::timestamptz AS covered_end,
  internal_at, started_at, (SELECT count(*) FROM finops_reconciliation.coverage_gap WHERE run_id = r.id) AS gaps
FROM finops_reconciliation.run r;
CREATE VIEW finops_reconciliation.finding_status AS
SELECT f.id, instance, request_id, f.kind, state, coalesce(c.revision, 0) AS revision, c.disposition
FROM finops_reconciliation.finding f LEFT JOIN finops_reconciliation.operator_case c
  ON c.kind = 'FINDING' AND c.target = f.id;
CREATE VIEW finops_reconciliation.work_status AS
SELECT w.id, w.payment_id, w.kind, w.state, w.reason, w.attempts, coalesce(c.revision, 0) AS revision, c.disposition
FROM finops.payment_recovery w LEFT JOIN finops_reconciliation.operator_case c ON c.kind = 'WORK' AND c.target = w.id
WHERE w.state = 'RECONCILIATION' OR c.target IS NOT NULL;
CREATE VIEW finops_reconciliation.audit_status AS
SELECT command, actor, action, kind, target, result, happened_at FROM finops_reconciliation.operator_audit;

REVOKE ALL ON ALL TABLES IN SCHEMA finops_reconciliation FROM PUBLIC;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA finops_reconciliation FROM PUBLIC;
