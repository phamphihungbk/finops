CREATE TABLE finops_delivery.replay_audit (
  attempt_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  quarantine_id bigint NOT NULL REFERENCES finops_delivery.quarantine (quarantine_id),
  actor name NOT NULL DEFAULT session_user,
  reason text NOT NULL,
  outcome text NOT NULL CHECK (outcome IN (
    'STARTED', 'APPLIED', 'DUPLICATE', 'FAILED', 'INTERRUPTED', 'REPLAY_IN_PROGRESS', 'ALREADY_RESOLVED'
  )),
  owner_pid integer,
  owner_started_at timestamptz,
  started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  finished_at timestamptz
);

CREATE UNIQUE INDEX one_active_quarantine_replay ON finops_delivery.replay_audit (quarantine_id)
  WHERE outcome = 'STARTED';

CREATE FUNCTION finops_delivery.apply_completion(event uuid, transfer uuid, occurrence timestamptz) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  INSERT INTO finops_delivery.consumer_receipt (consumer_name, event_id)
  VALUES ('transfer-completion', event) ON CONFLICT DO NOTHING;
  IF FOUND THEN
    INSERT INTO finops_delivery.transfer_completion (event_id, transfer_id, occurred_at)
    VALUES (event, transfer, occurrence) ON CONFLICT (transfer_id) DO NOTHING;
    IF NOT FOUND THEN
      RAISE EXCEPTION 'Conflicting completion event identity' USING ERRCODE = 'F4302';
    END IF;
    RETURN 'APPLIED';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM finops_delivery.transfer_completion p
    WHERE p.event_id = event AND p.transfer_id = transfer AND p.occurred_at = occurrence) THEN
    RAISE EXCEPTION 'Conflicting completion event identity' USING ERRCODE = 'F4301';
  END IF;
  RETURN 'DUPLICATE';
END;
$$;

CREATE FUNCTION finops_delivery.begin_replay(target bigint, operator_reason text)
RETURNS TABLE (attempt uuid, result text)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  acquired boolean;
  disposition text;
  started timestamptz := (SELECT backend_start FROM pg_stat_activity WHERE pid = pg_backend_pid());
BEGIN
  IF operator_reason IS NULL OR length(btrim(operator_reason)) NOT BETWEEN 1 AND 500 THEN
    RAISE EXCEPTION 'A replay reason of 1–500 characters is required' USING ERRCODE = '22023';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM finops_delivery.quarantine q WHERE q.quarantine_id = target) THEN
    RETURN QUERY SELECT NULL::uuid, 'NOT_FOUND'::text;
    RETURN;
  END IF;
  acquired := pg_try_advisory_lock(-target);
  IF NOT acquired THEN
    disposition := 'REPLAY_IN_PROGRESS';
  ELSIF EXISTS (SELECT 1 FROM finops_delivery.replay_audit a
    WHERE a.quarantine_id = target AND a.outcome = 'STARTED' AND a.owner_pid = pg_backend_pid()
      AND a.owner_started_at = started) THEN
    PERFORM pg_advisory_unlock(-target);
    disposition := 'REPLAY_IN_PROGRESS';
  ELSE
    UPDATE finops_delivery.replay_audit a SET outcome = 'INTERRUPTED', finished_at = clock_timestamp()
    WHERE a.quarantine_id = target AND a.outcome = 'STARTED';
    IF EXISTS (SELECT 1 FROM finops_delivery.quarantine q WHERE q.quarantine_id = target AND q.resolved_at IS NOT NULL) THEN
      PERFORM pg_advisory_unlock(-target);
      disposition := 'ALREADY_RESOLVED';
    ELSE
      disposition := 'STARTED';
    END IF;
  END IF;
  RETURN QUERY
    INSERT INTO finops_delivery.replay_audit (quarantine_id, reason, outcome, owner_pid, owner_started_at, finished_at)
    VALUES (target, btrim(operator_reason), disposition,
      CASE WHEN disposition = 'STARTED' THEN pg_backend_pid() END,
      CASE WHEN disposition = 'STARTED' THEN started END,
      CASE WHEN disposition <> 'STARTED' THEN clock_timestamp() END)
    RETURNING attempt_id, outcome;
END;
$$;

CREATE FUNCTION finops_delivery.active_replay(target_attempt uuid) RETURNS bigint
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT a.quarantine_id FROM finops_delivery.replay_audit a
  WHERE a.attempt_id = target_attempt AND a.outcome = 'STARTED' AND a.actor = session_user
    AND a.owner_pid = pg_backend_pid()
    AND a.owner_started_at = (SELECT backend_start FROM pg_stat_activity WHERE pid = pg_backend_pid())
    AND EXISTS (SELECT 1 FROM pg_locks l
      WHERE locktype = 'advisory' AND pid = pg_backend_pid() AND granted AND mode = 'ExclusiveLock'
        AND objsubid = 1 AND classid::bigint = ((-a.quarantine_id >> 32) & 4294967295)
        AND objid::bigint = (-a.quarantine_id & 4294967295)
        AND database = (SELECT oid FROM pg_database WHERE datname = current_database()))
$$;

CREATE FUNCTION finops_delivery.replay_record(target_attempt uuid)
RETURNS TABLE (original_key bytea, original_value bytea)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT q.original_key, q.original_value FROM finops_delivery.quarantine q
  WHERE q.quarantine_id = finops_delivery.active_replay(target_attempt)
$$;

CREATE FUNCTION finops_delivery.commit_replay(target_attempt uuid, event uuid, transfer uuid, occurrence timestamptz)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  target bigint := finops_delivery.active_replay(target_attempt);
  raw_key bytea;
  raw_value text;
  wire json;
  result text;
BEGIN
  IF target IS NULL THEN
    RAISE EXCEPTION 'No active replay owned by this connection' USING ERRCODE = '42501';
  END IF;
  SELECT q.original_key, convert_from(q.original_value, 'UTF8') INTO raw_key, raw_value
  FROM finops_delivery.quarantine q WHERE q.quarantine_id = target;
  IF raw_value IS NULL OR NOT (raw_value IS JSON OBJECT WITH UNIQUE KEYS) THEN
    RAISE EXCEPTION 'Invalid original replay record' USING ERRCODE = 'F4303';
  END IF;
  wire := raw_value::json;
  IF event IS NULL OR transfer IS NULL OR occurrence IS NULL
    OR (SELECT array_agg(k ORDER BY k COLLATE "C") FROM json_object_keys(wire) AS fields(k))
      IS DISTINCT FROM ARRAY['eventId', 'eventType', 'occurredAt', 'schemaVersion', 'transferId']
    OR json_typeof(wire->'eventType') IS DISTINCT FROM 'string'
    OR wire->>'eventType' IS DISTINCT FROM 'TransferCompleted'
    OR json_typeof(wire->'schemaVersion') IS DISTINCT FROM 'number'
    OR wire->>'schemaVersion' IS DISTINCT FROM '1'
    OR json_typeof(wire->'eventId') IS DISTINCT FROM 'string'
    OR lower(wire->>'eventId') IS DISTINCT FROM event::text
    OR json_typeof(wire->'transferId') IS DISTINCT FROM 'string'
    OR lower(wire->>'transferId') IS DISTINCT FROM transfer::text
    OR raw_key IS DISTINCT FROM convert_to(transfer::text, 'UTF8')
    OR json_typeof(wire->'occurredAt') IS DISTINCT FROM 'string'
    OR wire->>'occurredAt' !~* '^[+-]?[0-9]{4,}-[0-9]{2}-[0-9]{2}T([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](\.[0-9]{1,6}0{0,3})?(Z|[+-][0-9]{2}(:[0-9]{2}(:[0-9]{2})?)?)$'
    OR (wire->>'occurredAt')::timestamptz IS DISTINCT FROM occurrence THEN
    RAISE EXCEPTION 'Replay does not match the original wire record' USING ERRCODE = 'F4303';
  END IF;
  result := finops_delivery.apply_completion(event, transfer, occurrence);
  UPDATE finops_delivery.quarantine SET resolved_at = clock_timestamp() WHERE quarantine_id = target;
  UPDATE finops_delivery.replay_audit SET outcome = result, finished_at = clock_timestamp()
  WHERE attempt_id = target_attempt;
  RETURN result;
END;
$$;

CREATE FUNCTION finops_delivery.fail_replay(target_attempt uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  IF finops_delivery.active_replay(target_attempt) IS NULL THEN RETURN false; END IF;
  UPDATE finops_delivery.replay_audit SET outcome = 'FAILED', finished_at = clock_timestamp()
  WHERE attempt_id = target_attempt;
  RETURN true;
END;
$$;

REVOKE ALL ON FUNCTION finops_delivery.apply_completion(uuid, uuid, timestamptz),
  finops_delivery.begin_replay(bigint, text), finops_delivery.active_replay(uuid), finops_delivery.replay_record(uuid),
  finops_delivery.commit_replay(uuid, uuid, uuid, timestamptz), finops_delivery.fail_replay(uuid) FROM PUBLIC;

CREATE FUNCTION finops_delivery.recovery_totals()
RETURNS TABLE (unresolved bigint, resolved bigint, applied bigint, duplicates bigint, failed bigint, interrupted bigint)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT (SELECT count(*) FROM finops_delivery.quarantine WHERE resolved_at IS NULL),
    (SELECT count(*) FROM finops_delivery.quarantine WHERE resolved_at IS NOT NULL),
    count(*) FILTER (WHERE outcome = 'APPLIED'), count(*) FILTER (WHERE outcome = 'DUPLICATE'),
    count(*) FILTER (WHERE outcome = 'FAILED'), count(*) FILTER (WHERE outcome = 'INTERRUPTED')
  FROM finops_delivery.replay_audit
$$;
REVOKE ALL ON FUNCTION finops_delivery.recovery_totals() FROM PUBLIC;
