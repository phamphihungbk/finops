ALTER TABLE finops.outbox_event
  ADD COLUMN attempt_count bigint NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
  ADD COLUMN next_eligible_at timestamptz NOT NULL DEFAULT '-infinity',
  ADD COLUMN parked_reason text,
  ADD CONSTRAINT parked_outbox_unpublished CHECK (parked_reason IS NULL OR published_at IS NULL);

CREATE TABLE finops.outbox_release_audit (
  release_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  event_id uuid NOT NULL REFERENCES finops.outbox_event (event_id),
  actor name NOT NULL DEFAULT session_user,
  reason text NOT NULL,
  prior_attempt_count bigint NOT NULL,
  prior_parked_reason text NOT NULL,
  released_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE FUNCTION finops.claim_outbox_events(
  batch_size integer, lease_ms integer, first_ms integer, second_ms integer, probe_ms integer
) RETURNS TABLE (
  event_id uuid, event_type text, schema_version smallint, transfer_id uuid,
  occurred_at timestamptz, lease_token uuid, expires_at timestamptz
)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  candidates uuid[];
  checked_at timestamptz;
  claimed_at timestamptz;
BEGIN
  IF batch_size IS NULL OR batch_size NOT BETWEEN 1 AND 100
    OR lease_ms IS NULL OR lease_ms NOT BETWEEN 1000 AND 300000
    OR first_ms IS NULL OR first_ms NOT BETWEEN 1 AND 86400000
    OR second_ms IS NULL OR second_ms NOT BETWEEN first_ms AND 86400000
    OR probe_ms IS NULL OR probe_ms NOT BETWEEN second_ms AND 86400000 THEN
    RAISE EXCEPTION 'Invalid outbox claim or retry policy' USING ERRCODE = '22023';
  END IF;

  checked_at := clock_timestamp();
  SELECT array_agg(candidate.event_id) INTO candidates
  FROM (
    SELECT e.event_id FROM finops.outbox_event e
    WHERE e.published_at IS NULL AND e.parked_reason IS NULL
      AND (e.expires_at IS NULL OR e.expires_at <= checked_at)
      AND e.next_eligible_at <= checked_at
      AND e.recording_xid IS DISTINCT FROM pg_current_xact_id_if_assigned()
    ORDER BY e.recorded_at, e.event_id
    LIMIT batch_size
    FOR NO KEY UPDATE SKIP LOCKED
  ) candidate;

  claimed_at := clock_timestamp();
  RETURN QUERY
  WITH claimed AS (
    UPDATE finops.outbox_event e
    SET lease_token = gen_random_uuid(), expires_at = claimed_at + lease_ms * interval '1 millisecond',
        attempt_count = e.attempt_count + 1,
        next_eligible_at = claimed_at + (0.8 + random() * 0.4) *
          (CASE e.attempt_count WHEN 0 THEN first_ms WHEN 1 THEN second_ms ELSE probe_ms END) * interval '1 millisecond'
    WHERE e.event_id = ANY(candidates)
    RETURNING e.*
  )
  SELECT c.event_id, c.event_type, c.schema_version, c.transfer_id, c.occurred_at, c.lease_token, c.expires_at
  FROM claimed c ORDER BY c.recorded_at, c.event_id;
END;
$$;

CREATE OR REPLACE FUNCTION finops.claim_outbox_events(batch_size integer, lease_ms integer)
RETURNS TABLE (
  event_id uuid, event_type text, schema_version smallint, transfer_id uuid,
  occurred_at timestamptz, lease_token uuid, expires_at timestamptz
)
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT * FROM finops.claim_outbox_events(batch_size, lease_ms, 30000, 60000, 120000)
$$;

CREATE FUNCTION finops.park_outbox_event(target_event uuid, claim_token uuid, failure_code text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  claimed finops.outbox_event%ROWTYPE;
BEGIN
  IF failure_code IS NULL OR failure_code NOT IN ('RECORD_TOO_LARGE', 'SERIALIZATION') THEN
    RAISE EXCEPTION 'Invalid publication failure code' USING ERRCODE = '22023';
  END IF;
  SELECT * INTO claimed FROM finops.outbox_event WHERE event_id = target_event FOR NO KEY UPDATE;
  IF NOT FOUND OR claim_token IS NULL OR claimed.lease_token IS DISTINCT FROM claim_token
    OR claimed.expires_at <= clock_timestamp() OR claimed.parked_reason IS NOT NULL THEN
    RETURN false;
  END IF;
  -- Invalidate the token while preserving its original expiry as a minimum eligibility time.
  UPDATE finops.outbox_event
  SET parked_reason = failure_code, next_eligible_at = greatest(next_eligible_at, expires_at),
      lease_token = NULL, expires_at = NULL
  WHERE event_id = target_event;
  RETURN true;
END;
$$;

CREATE FUNCTION finops.release_outbox_event(target_event uuid, operator_reason text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  parked finops.outbox_event%ROWTYPE;
BEGIN
  IF operator_reason IS NULL OR length(btrim(operator_reason)) NOT BETWEEN 1 AND 500 THEN
    RAISE EXCEPTION 'A release reason of 1–500 characters is required' USING ERRCODE = '22023';
  END IF;
  SELECT * INTO parked FROM finops.outbox_event WHERE event_id = target_event FOR NO KEY UPDATE;
  IF NOT FOUND OR parked.parked_reason IS NULL OR parked.published_at IS NOT NULL THEN
    RETURN false;
  END IF;
  INSERT INTO finops.outbox_release_audit (event_id, reason, prior_attempt_count, prior_parked_reason)
  VALUES (target_event, btrim(operator_reason), parked.attempt_count, parked.parked_reason);
  UPDATE finops.outbox_event SET parked_reason = NULL, attempt_count = 0 WHERE event_id = target_event;
  RETURN true;
END;
$$;

CREATE FUNCTION finops.outbox_backlog()
RETURNS TABLE (pending bigint, parked bigint, oldest_age_seconds double precision)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT count(*) FILTER (WHERE parked_reason IS NULL), count(*) FILTER (WHERE parked_reason IS NOT NULL),
    coalesce(extract(epoch FROM statement_timestamp() - min(recorded_at)), 0)::double precision
  FROM finops.outbox_event WHERE published_at IS NULL
$$;

CREATE VIEW finops.outbox_recovery_status AS
  SELECT event_id, recorded_at, published_at, expires_at, attempt_count, next_eligible_at, parked_reason
  FROM finops.outbox_event;

REVOKE ALL ON FUNCTION finops.claim_outbox_events(integer, integer, integer, integer, integer),
  finops.park_outbox_event(uuid, uuid, text), finops.release_outbox_event(uuid, text), finops.outbox_backlog()
  FROM PUBLIC;
