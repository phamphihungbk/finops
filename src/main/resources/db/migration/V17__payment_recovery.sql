CREATE TABLE finops.payment_recovery (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  payment_id uuid NOT NULL REFERENCES finops.payment(id),
  kind text NOT NULL CHECK (kind IN ('OUTCOME', 'REVERSAL')),
  state text NOT NULL DEFAULT 'READY' CHECK (state IN ('READY', 'COMPLETE', 'RECONCILIATION')),
  attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
  next_eligible_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  dispatch_until timestamptz,
  worker_id uuid,
  claim_token uuid,
  lease_until timestamptz,
  last_checked_at timestamptz,
  reason text CHECK (reason IN ('PENDING', 'NOT_EXECUTED', 'STALE', 'STATUS_UNAVAILABLE',
    'APPLY_DISABLED', 'PIN_MISMATCH', 'EVIDENCE_CONFLICT', 'EXHAUSTED')),
  UNIQUE (payment_id, kind),
  CHECK (num_nonnulls(worker_id, claim_token, lease_until) IN (0, 3)),
  CHECK (kind = 'OUTCOME' OR dispatch_until IS NULL),
  CHECK (state = 'READY' OR claim_token IS NULL)
);
CREATE INDEX payment_recovery_due ON finops.payment_recovery(next_eligible_at, id) WHERE state = 'READY';
CREATE INDEX payment_recovery_owner ON finops.payment_recovery(worker_id) WHERE state = 'READY';

-- Legacy start callers use a conservative maximum. The current coordinator supplies its actual bound below.
CREATE FUNCTION finops.enqueue_payment_recovery() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  IF TG_TABLE_NAME = 'payment' THEN
    INSERT INTO finops.payment_recovery(payment_id, kind, dispatch_until)
      VALUES (NEW.id, 'OUTCOME', clock_timestamp() + interval '2 hours') ON CONFLICT DO NOTHING;
  ELSE
    INSERT INTO finops.payment_recovery(payment_id, kind)
      VALUES (NEW.payment_id, 'REVERSAL') ON CONFLICT DO NOTHING;
  END IF;
  RETURN NULL;
END;
$$;
CREATE TRIGGER payment_recovery_after_start AFTER UPDATE OF lifecycle ON finops.payment
  FOR EACH ROW WHEN (OLD.lifecycle = 'RESERVED' AND NEW.lifecycle = 'SUBMISSION_STARTED')
  EXECUTE FUNCTION finops.enqueue_payment_recovery();
CREATE TRIGGER payment_recovery_after_confirmation AFTER INSERT ON finops.payment_reversal_confirmation
  FOR EACH ROW EXECUTE FUNCTION finops.enqueue_payment_recovery();

CREATE FUNCTION finops.seed_payment_recovery() RETURNS void
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  INSERT INTO finops.payment_recovery(payment_id, kind)
    SELECT id, 'OUTCOME' FROM finops.payment WHERE lifecycle = 'SUBMISSION_STARTED'
    UNION ALL
    SELECT c.payment_id, 'REVERSAL' FROM finops.payment_reversal_confirmation c
      WHERE NOT EXISTS (SELECT 1 FROM finops.payment_reversal r WHERE r.payment_id = c.payment_id)
    ON CONFLICT DO NOTHING
$$;
SELECT finops.seed_payment_recovery();

CREATE FUNCTION finops.start_recoverable_payment(
  target uuid, actor uuid, version bigint, instance uuid, fence uuid, window_ms bigint
) RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  result text;
BEGIN
  IF window_ms IS NULL OR window_ms NOT BETWEEN 1 AND 7200000 THEN
    RETURN 'INVALID_INPUT';
  END IF;
  result := finops.start_payment_submission(target, actor, version, instance, fence);
  IF result = 'STARTED' THEN
    UPDATE finops.payment_recovery SET dispatch_until = clock_timestamp() + window_ms * interval '1 millisecond'
      WHERE payment_id = target AND kind = 'OUTCOME';
  END IF;
  RETURN result;
END;
$$;

CREATE FUNCTION finops.close_payment_dispatch(target uuid, fence uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  UPDATE finops.payment_recovery w SET dispatch_until = NULL
    FROM finops.payment p WHERE p.id = target AND p.submission_fence_hash = sha256(uuid_send(fence))
      AND w.payment_id = p.id AND w.kind = 'OUTCOME' AND w.dispatch_until > clock_timestamp();
  RETURN FOUND;
END;
$$;

CREATE FUNCTION finops.payment_recovery_resolved(target uuid, work_kind text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT CASE WHEN work_kind = 'OUTCOME'
    THEN EXISTS (SELECT 1 FROM finops.payment_application WHERE payment_id = target)
    ELSE EXISTS (SELECT 1 FROM finops.payment_reversal WHERE payment_id = target)
  END
$$;

CREATE FUNCTION finops.claim_payment_recovery(
  worker uuid, provider_enabled boolean, apply_enabled boolean, max_attempts integer,
  lease_ms bigint, initial_ms bigint, cap_ms bigint
) RETURNS SETOF finops.payment_recovery
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  candidate finops.payment_recovery%ROWTYPE;
  sampled timestamptz;
  delay_ms bigint;
BEGIN
  IF worker IS NULL OR provider_enabled IS NULL OR apply_enabled IS NULL OR max_attempts IS NULL
    OR lease_ms IS NULL OR initial_ms IS NULL OR cap_ms IS NULL OR max_attempts NOT BETWEEN 1 AND 1000
    OR lease_ms NOT BETWEEN 1 AND 3600000 OR initial_ms NOT BETWEEN 1 AND cap_ms OR cap_ms > 3600000 THEN
    RAISE EXCEPTION 'Invalid recovery claim parameters' USING ERRCODE = '22023';
  END IF;
  IF NOT pg_try_advisory_xact_lock(hashtextextended(worker::text, 55)) THEN
    RETURN;
  END IF;
  sampled := clock_timestamp();
  IF EXISTS (SELECT 1 FROM finops.payment_recovery
    WHERE state = 'READY' AND worker_id = worker AND lease_until > sampled) THEN
    RETURN;
  END IF;

  -- Expiry bookkeeping never gives the abandoned worker a token or consumes a new attempt.
  SELECT w.* INTO candidate FROM finops.payment_recovery w
    WHERE w.state = 'READY' AND w.attempts >= max_attempts AND w.next_eligible_at <= sampled
      AND (w.dispatch_until IS NULL OR w.dispatch_until <= sampled)
      AND (w.lease_until IS NULL OR w.lease_until <= sampled)
    ORDER BY w.next_eligible_at, w.id LIMIT 1 FOR UPDATE OF w SKIP LOCKED;
  IF FOUND THEN
    UPDATE finops.payment_recovery SET
      state = CASE WHEN finops.payment_recovery_resolved(candidate.payment_id, candidate.kind)
        THEN 'COMPLETE' ELSE 'RECONCILIATION' END,
      reason = CASE WHEN finops.payment_recovery_resolved(candidate.payment_id, candidate.kind)
        THEN NULL ELSE 'EXHAUSTED' END,
      worker_id = NULL, claim_token = NULL, lease_until = NULL
    WHERE id = candidate.id;
  END IF;

  SELECT w.* INTO candidate FROM finops.payment_recovery w JOIN finops.payment p ON p.id = w.payment_id
    WHERE w.state = 'READY' AND w.attempts < max_attempts AND w.next_eligible_at <= sampled
      AND (w.dispatch_until IS NULL OR w.dispatch_until <= sampled)
      AND (w.lease_until IS NULL OR w.lease_until <= sampled)
      AND (
        finops.payment_recovery_resolved(w.payment_id, w.kind)
        OR CASE WHEN w.kind = 'REVERSAL' OR p.provider_outcome IN ('SUCCEEDED', 'REJECTED')
             THEN apply_enabled ELSE provider_enabled END
      )
    ORDER BY w.next_eligible_at, w.id LIMIT 1 FOR UPDATE OF w SKIP LOCKED;
  IF FOUND THEN
    delay_ms := least(cap_ms, initial_ms * (2::bigint ^ least(candidate.attempts, 31)))::bigint;
    delay_ms := least(cap_ms, delay_ms + floor((random() - 0.5) * (delay_ms / 2))::bigint);
    delay_ms := greatest(1, delay_ms);
    RETURN QUERY UPDATE finops.payment_recovery w SET worker_id = worker, claim_token = gen_random_uuid(),
      lease_until = sampled + lease_ms * interval '1 millisecond',
      attempts = w.attempts + 1, next_eligible_at = sampled + delay_ms * interval '1 millisecond'
      WHERE w.id = candidate.id RETURNING w.*;
  END IF;
END;
$$;

CREATE FUNCTION finops.require_payment_recovery_claim(work_id bigint, token uuid) RETURNS finops.payment_recovery
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  work finops.payment_recovery%ROWTYPE;
BEGIN
  SELECT * INTO work FROM finops.payment_recovery WHERE id = work_id FOR UPDATE;
  IF NOT FOUND OR work.state <> 'READY' OR token IS NULL OR work.claim_token IS DISTINCT FROM token
    OR work.lease_until <= clock_timestamp() THEN
    RAISE EXCEPTION 'Payment recovery claim is stale or expired' USING ERRCODE = '55000';
  END IF;
  RETURN work;
END;
$$;

CREATE FUNCTION finops.finish_payment_recovery(work_id bigint, token uuid, reason_code text, max_attempts integer)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  work finops.payment_recovery%ROWTYPE;
  result text;
BEGIN
  work := finops.require_payment_recovery_claim(work_id, token);
  IF finops.payment_recovery_resolved(work.payment_id, work.kind) THEN
    result := 'COMPLETE';
    reason_code := NULL;
  ELSIF reason_code IN ('PIN_MISMATCH', 'EVIDENCE_CONFLICT') THEN
    result := 'RECONCILIATION';
  ELSIF work.attempts >= max_attempts THEN
    result := 'RECONCILIATION';
    reason_code := 'EXHAUSTED';
  ELSIF reason_code IN ('PENDING', 'NOT_EXECUTED', 'STALE', 'STATUS_UNAVAILABLE', 'APPLY_DISABLED') THEN
    result := 'READY';
  ELSE
    RAISE EXCEPTION 'Recovery completion requires a committed effect' USING ERRCODE = '23514';
  END IF;
  PERFORM finops.require_payment_recovery_claim(work_id, token);
  UPDATE finops.payment_recovery SET state = result, reason = reason_code, last_checked_at = clock_timestamp(),
    worker_id = NULL, claim_token = NULL, lease_until = NULL WHERE id = work_id;
  RETURN result;
END;
$$;

CREATE FUNCTION finops.verify_recovery_completion_lease() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  IF OLD.attempts = NEW.attempts AND OLD.lease_until <= clock_timestamp()
    AND NEW.last_checked_at IS DISTINCT FROM OLD.last_checked_at THEN
    RAISE EXCEPTION 'Payment recovery lease expired before commit' USING ERRCODE = '55000';
  END IF;
  RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER recovery_completion_requires_live_lease AFTER UPDATE ON finops.payment_recovery
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
  WHEN (OLD.claim_token IS NOT NULL AND NEW.last_checked_at IS DISTINCT FROM OLD.last_checked_at)
  EXECUTE FUNCTION finops.verify_recovery_completion_lease();

CREATE FUNCTION finops.record_recovered_payment_snapshot(
  work_id bigint, token uuid, request uuid, beneficiary text, minor bigint, code text, outcome text, revision bigint
) RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  target uuid;
  work finops.payment_recovery%ROWTYPE;
  result text;
BEGIN
  SELECT payment_id INTO target FROM finops.payment_recovery WHERE id = work_id;
  PERFORM 1 FROM finops.payment WHERE id = target FOR NO KEY UPDATE;
  work := finops.require_payment_recovery_claim(work_id, token);
  IF work.kind <> 'OUTCOME' THEN
    RAISE EXCEPTION 'Cannot record outcome evidence for reversal work' USING ERRCODE = '23514';
  END IF;
  result := finops.record_current_payment_observation(target, request, beneficiary, minor, code, outcome, revision, NULL);
  PERFORM finops.require_payment_recovery_claim(work_id, token);
  UPDATE finops.payment_recovery SET last_checked_at = clock_timestamp() WHERE id = work_id;
  RETURN result;
END;
$$;

CREATE FUNCTION finops.apply_recovered_payment(work_id bigint, token uuid) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  target uuid;
  work finops.payment_recovery%ROWTYPE;
  intent finops.payment%ROWTYPE;
  confirmation uuid;
  result text;
BEGIN
  SELECT payment_id INTO target FROM finops.payment_recovery WHERE id = work_id;
  PERFORM finops.lock_payment_effect_balances(target, true);
  SELECT * INTO intent FROM finops.payment WHERE id = target FOR NO KEY UPDATE;
  work := finops.require_payment_recovery_claim(work_id, token);
  IF finops.payment_recovery_resolved(target, work.kind) THEN
    RETURN finops.finish_payment_recovery(work_id, token, NULL, work.attempts);
  END IF;
  IF work.kind = 'OUTCOME' THEN
    SELECT r.result INTO result
      FROM finops.apply_payment_outcome(target, intent.provider_request_id, intent.provider_revision, intent.version) r;
  ELSE
    SELECT reversal_id INTO confirmation FROM finops.payment_reversal_confirmation WHERE payment_id = target;
    SELECT r.result INTO result FROM finops.apply_payment_reversal(target, confirmation, intent.version) r;
  END IF;
  IF result IS NULL OR result NOT IN ('SUCCEEDED', 'REJECTED', 'REVERSED') THEN
    RAISE EXCEPTION 'Stored evidence cannot be applied for recovery' USING ERRCODE = '23514';
  END IF;
  RETURN finops.finish_payment_recovery(work_id, token, NULL, work.attempts);
END;
$$;

CREATE VIEW finops.payment_recovery_diagnostics AS
SELECT w.id, w.payment_id, w.kind, w.state, w.attempts, w.next_eligible_at, w.last_checked_at, w.reason,
  CASE w.kind WHEN 'OUTCOME' THEN a.journal_id ELSE r.journal_id END AS journal_id
FROM finops.payment_recovery w
LEFT JOIN finops.payment_application a ON a.payment_id = w.payment_id AND w.state = 'COMPLETE'
LEFT JOIN finops.payment_reversal r ON r.payment_id = w.payment_id AND w.state = 'COMPLETE';

CREATE FUNCTION finops.read_payment_recovery_claim(work_id bigint, token uuid)
RETURNS TABLE(work_kind text, resolved boolean, terminal boolean, instance uuid,
  provider_request_id uuid, beneficiary_reference text, amount_minor bigint, currency text)
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT w.kind, finops.payment_recovery_resolved(w.payment_id, w.kind),
    coalesce(p.provider_outcome IN ('SUCCEEDED', 'REJECTED'), false), p.simulator_instance_id,
    p.provider_request_id, p.beneficiary_reference, p.amount_minor, p.currency::text
  FROM finops.payment_recovery w JOIN finops.payment p ON p.id = w.payment_id
  WHERE w.id = work_id AND w.state = 'READY' AND w.claim_token = token AND w.lease_until > clock_timestamp()
$$;

REVOKE ALL ON finops.payment_recovery, finops.payment_recovery_diagnostics FROM PUBLIC;
REVOKE ALL ON FUNCTION finops.enqueue_payment_recovery(), finops.seed_payment_recovery(),
  finops.start_recoverable_payment(uuid, uuid, bigint, uuid, uuid, bigint), finops.close_payment_dispatch(uuid, uuid),
  finops.payment_recovery_resolved(uuid, text),
  finops.claim_payment_recovery(uuid, boolean, boolean, integer, bigint, bigint, bigint),
  finops.require_payment_recovery_claim(bigint, uuid), finops.finish_payment_recovery(bigint, uuid, text, integer),
  finops.verify_recovery_completion_lease(),
  finops.record_recovered_payment_snapshot(bigint, uuid, uuid, text, bigint, text, text, bigint),
  finops.apply_recovered_payment(bigint, uuid), finops.read_payment_recovery_claim(bigint, uuid) FROM PUBLIC;
