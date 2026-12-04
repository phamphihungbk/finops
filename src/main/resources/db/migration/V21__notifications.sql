CREATE SCHEMA finops_notifications;
REVOKE ALL ON SCHEMA finops_notifications FROM PUBLIC;

CREATE TABLE finops_notifications.consumer_receipt (
  consumer_name text NOT NULL CHECK (consumer_name = 'notifications'),
  event_id uuid NOT NULL,
  PRIMARY KEY (consumer_name, event_id)
);

CREATE TABLE finops_notifications.notification (
  event_id uuid PRIMARY KEY,
  transfer_id uuid NOT NULL UNIQUE,
  occurred_at timestamptz NOT NULL,
  recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE finops_notifications.quarantine (
  quarantine_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  consumer_name text NOT NULL CHECK (consumer_name = 'notifications'),
  cluster_id text NOT NULL,
  topic_id text NOT NULL,
  topic_name text NOT NULL,
  partition_id integer NOT NULL CHECK (partition_id >= 0),
  source_offset bigint NOT NULL CHECK (source_offset >= 0),
  original_key bytea,
  original_value bytea,
  failure_code text NOT NULL CHECK (failure_code IN ('INVALID_RECORD', 'EVENT_ID_CONFLICT', 'TRANSFER_ID_CONFLICT')),
  quarantined_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  resolved_at timestamptz,
  UNIQUE (consumer_name, cluster_id, topic_id, partition_id, source_offset)
);

CREATE VIEW finops_notifications.quarantine_status AS
  SELECT quarantine_id, consumer_name, cluster_id, topic_id, topic_name, partition_id, source_offset,
    failure_code, quarantined_at, resolved_at FROM finops_notifications.quarantine;

CREATE FUNCTION finops_notifications.check_quarantine(
  consumer text, cluster text, topic text, part integer, record_offset bigint, key_bytes bytea, value_bytes bytea
) RETURNS text LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT coalesce((SELECT CASE WHEN q.original_key IS NOT DISTINCT FROM key_bytes
    AND q.original_value IS NOT DISTINCT FROM value_bytes THEN 'MATCH' ELSE 'MISMATCH' END
    FROM finops_notifications.quarantine q WHERE q.consumer_name = consumer AND q.cluster_id = cluster
      AND q.topic_id = topic AND q.partition_id = part AND q.source_offset = record_offset), 'ABSENT')
$$;

CREATE FUNCTION finops_notifications.quarantine_record(
  consumer text, cluster text, topic text, display_topic text, part integer, record_offset bigint,
  key_bytes bytea, value_bytes bytea, failure text
) RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  INSERT INTO finops_notifications.quarantine (
    consumer_name, cluster_id, topic_id, topic_name, partition_id, source_offset, original_key, original_value, failure_code
  ) VALUES (consumer, cluster, topic, display_topic, part, record_offset, key_bytes, value_bytes, failure)
  ON CONFLICT (consumer_name, cluster_id, topic_id, partition_id, source_offset) DO NOTHING;
  RETURN finops_notifications.check_quarantine(consumer, cluster, topic, part, record_offset, key_bytes, value_bytes);
END;
$$;

REVOKE ALL ON FUNCTION finops_notifications.check_quarantine(text, text, text, integer, bigint, bytea, bytea),
  finops_notifications.quarantine_record(text, text, text, text, integer, bigint, bytea, bytea, text) FROM PUBLIC;

CREATE TABLE finops_notifications.replay_audit (
  attempt_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  quarantine_id bigint NOT NULL REFERENCES finops_notifications.quarantine (quarantine_id),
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

CREATE UNIQUE INDEX one_active_quarantine_replay ON finops_notifications.replay_audit (quarantine_id)
  WHERE outcome = 'STARTED';

CREATE FUNCTION finops_notifications.apply_notification(event uuid, transfer uuid, occurrence timestamptz) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  INSERT INTO finops_notifications.consumer_receipt (consumer_name, event_id)
  VALUES ('notifications', event) ON CONFLICT DO NOTHING;
  IF FOUND THEN
    INSERT INTO finops_notifications.notification (event_id, transfer_id, occurred_at)
    VALUES (event, transfer, occurrence) ON CONFLICT (transfer_id) DO NOTHING;
    IF NOT FOUND THEN
      RAISE EXCEPTION 'Conflicting notification event identity' USING ERRCODE = 'F4302';
    END IF;
    RETURN 'APPLIED';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM finops_notifications.notification p
    WHERE p.event_id = event AND p.transfer_id = transfer AND p.occurred_at = occurrence) THEN
    RAISE EXCEPTION 'Conflicting notification event identity' USING ERRCODE = 'F4301';
  END IF;
  RETURN 'DUPLICATE';
END;
$$;

CREATE FUNCTION finops_notifications.begin_replay(target bigint, operator_reason text)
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
  IF NOT EXISTS (SELECT 1 FROM finops_notifications.quarantine q WHERE q.quarantine_id = target) THEN
    RETURN QUERY SELECT NULL::uuid, 'NOT_FOUND'::text;
    RETURN;
  END IF;
  -- Transfer Completion owns the negative bigint replay lock keys.
  acquired := pg_try_advisory_lock(target);
  IF NOT acquired THEN
    disposition := 'REPLAY_IN_PROGRESS';
  ELSIF EXISTS (SELECT 1 FROM finops_notifications.replay_audit a
    WHERE a.quarantine_id = target AND a.outcome = 'STARTED' AND a.owner_pid = pg_backend_pid()
      AND a.owner_started_at = started) THEN
    PERFORM pg_advisory_unlock(target);
    disposition := 'REPLAY_IN_PROGRESS';
  ELSE
    UPDATE finops_notifications.replay_audit a SET outcome = 'INTERRUPTED', finished_at = clock_timestamp()
    WHERE a.quarantine_id = target AND a.outcome = 'STARTED';
    IF EXISTS (SELECT 1 FROM finops_notifications.quarantine q WHERE q.quarantine_id = target AND q.resolved_at IS NOT NULL) THEN
      PERFORM pg_advisory_unlock(target);
      disposition := 'ALREADY_RESOLVED';
    ELSE
      disposition := 'STARTED';
    END IF;
  END IF;
  RETURN QUERY
    INSERT INTO finops_notifications.replay_audit (quarantine_id, reason, outcome, owner_pid, owner_started_at, finished_at)
    VALUES (target, btrim(operator_reason), disposition,
      CASE WHEN disposition = 'STARTED' THEN pg_backend_pid() END,
      CASE WHEN disposition = 'STARTED' THEN started END,
      CASE WHEN disposition <> 'STARTED' THEN clock_timestamp() END)
    RETURNING attempt_id, outcome;
END;
$$;

CREATE FUNCTION finops_notifications.active_replay(target_attempt uuid) RETURNS bigint
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT a.quarantine_id FROM finops_notifications.replay_audit a
  WHERE a.attempt_id = target_attempt AND a.outcome = 'STARTED' AND a.actor = session_user
    AND a.owner_pid = pg_backend_pid()
    AND a.owner_started_at = (SELECT backend_start FROM pg_stat_activity WHERE pid = pg_backend_pid())
    AND EXISTS (SELECT 1 FROM pg_locks l
      WHERE locktype = 'advisory' AND pid = pg_backend_pid() AND granted AND mode = 'ExclusiveLock'
        AND objsubid = 1 AND classid::bigint = ((a.quarantine_id >> 32) & 4294967295)
        AND objid::bigint = (a.quarantine_id & 4294967295)
        AND database = (SELECT oid FROM pg_database WHERE datname = current_database()))
$$;

CREATE FUNCTION finops_notifications.replay_record(target_attempt uuid)
RETURNS TABLE (original_key bytea, original_value bytea)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT q.original_key, q.original_value FROM finops_notifications.quarantine q
  WHERE q.quarantine_id = finops_notifications.active_replay(target_attempt)
$$;

CREATE FUNCTION finops_notifications.commit_replay(target_attempt uuid, event uuid, transfer uuid, occurrence timestamptz)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  target bigint := finops_notifications.active_replay(target_attempt);
  raw_key bytea;
  raw_value text;
  wire json;
  result text;
BEGIN
  IF target IS NULL THEN
    RAISE EXCEPTION 'No active replay owned by this connection' USING ERRCODE = '42501';
  END IF;
  SELECT q.original_key, convert_from(q.original_value, 'UTF8') INTO raw_key, raw_value
  FROM finops_notifications.quarantine q WHERE q.quarantine_id = target;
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
  result := finops_notifications.apply_notification(event, transfer, occurrence);
  UPDATE finops_notifications.quarantine SET resolved_at = clock_timestamp() WHERE quarantine_id = target;
  UPDATE finops_notifications.replay_audit SET outcome = result, finished_at = clock_timestamp()
  WHERE attempt_id = target_attempt;
  RETURN result;
END;
$$;

CREATE FUNCTION finops_notifications.fail_replay(target_attempt uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  IF finops_notifications.active_replay(target_attempt) IS NULL THEN RETURN false; END IF;
  UPDATE finops_notifications.replay_audit SET outcome = 'FAILED', finished_at = clock_timestamp()
  WHERE attempt_id = target_attempt;
  RETURN true;
END;
$$;

REVOKE ALL ON FUNCTION finops_notifications.apply_notification(uuid, uuid, timestamptz),
  finops_notifications.begin_replay(bigint, text), finops_notifications.active_replay(uuid), finops_notifications.replay_record(uuid),
  finops_notifications.commit_replay(uuid, uuid, uuid, timestamptz), finops_notifications.fail_replay(uuid) FROM PUBLIC;

CREATE FUNCTION finops_notifications.recovery_totals()
RETURNS TABLE (unresolved bigint, resolved bigint, applied bigint, duplicates bigint, failed bigint, interrupted bigint)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT (SELECT count(*) FROM finops_notifications.quarantine WHERE resolved_at IS NULL),
    (SELECT count(*) FROM finops_notifications.quarantine WHERE resolved_at IS NOT NULL),
    count(*) FILTER (WHERE outcome = 'APPLIED'), count(*) FILTER (WHERE outcome = 'DUPLICATE'),
    count(*) FILTER (WHERE outcome = 'FAILED'), count(*) FILTER (WHERE outcome = 'INTERRUPTED')
  FROM finops_notifications.replay_audit
$$;
REVOKE ALL ON FUNCTION finops_notifications.recovery_totals() FROM PUBLIC;

CREATE VIEW finops_notifications.replay_status AS
  SELECT attempt_id, quarantine_id, actor, reason, outcome, started_at, finished_at
  FROM finops_notifications.replay_audit;
