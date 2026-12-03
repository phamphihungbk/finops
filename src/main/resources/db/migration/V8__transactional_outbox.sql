ALTER TABLE finops.transfer
  ADD COLUMN expected_event_id uuid,
  ADD CONSTRAINT transfer_expected_event_unique UNIQUE (expected_event_id),
  ADD CONSTRAINT transfer_outbox_identity UNIQUE (id, expected_event_id, completed_at);

CREATE FUNCTION finops.require_transfer_event_id() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  IF NEW.expected_event_id IS NULL THEN
    RAISE EXCEPTION 'A new transfer requires an expected event ID' USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END;
$$;

CREATE TRIGGER transfer_requires_event_id BEFORE INSERT ON finops.transfer
  FOR EACH ROW EXECUTE FUNCTION finops.require_transfer_event_id();

CREATE TABLE finops.outbox_event (
  event_id uuid PRIMARY KEY,
  event_type text NOT NULL CHECK (event_type = 'TransferCompleted'),
  schema_version smallint NOT NULL CHECK (schema_version = 1),
  transfer_id uuid NOT NULL,
  occurred_at timestamptz NOT NULL,
  recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  recording_xid xid8 NOT NULL DEFAULT pg_current_xact_id(),
  lease_token uuid,
  expires_at timestamptz,
  published_at timestamptz,
  CONSTRAINT outbox_delivery_state CHECK (
    num_nonnulls(lease_token, expires_at) IN (0, 2)
    AND (published_at IS NULL OR lease_token IS NULL)
  ),
  CONSTRAINT outbox_event_matches_transfer
    FOREIGN KEY (transfer_id, event_id, occurred_at)
    REFERENCES finops.transfer (id, expected_event_id, completed_at)
    DEFERRABLE INITIALLY DEFERRED
);

ALTER TABLE finops.transfer ADD CONSTRAINT transfer_requires_outbox_event
  FOREIGN KEY (expected_event_id) REFERENCES finops.outbox_event (event_id)
  DEFERRABLE INITIALLY DEFERRED;

CREATE INDEX outbox_unpublished_order ON finops.outbox_event (recorded_at, event_id)
  WHERE published_at IS NULL;

CREATE FUNCTION finops.outbox_lease_active(expires_at timestamptz, checked_at timestamptz) RETURNS boolean
LANGUAGE sql IMMUTABLE STRICT SET search_path = pg_catalog, pg_temp AS $$
  SELECT checked_at < expires_at
$$;

CREATE FUNCTION finops.claim_outbox_events(batch_size integer, lease_ms integer)
RETURNS TABLE (
  event_id uuid, event_type text, schema_version smallint, transfer_id uuid,
  occurred_at timestamptz, lease_token uuid, expires_at timestamptz
)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  candidates uuid[];
  eligibility_time timestamptz;
  lease_deadline timestamptz;
BEGIN
  IF batch_size IS NULL OR batch_size NOT BETWEEN 1 AND 100
    OR lease_ms IS NULL OR lease_ms NOT BETWEEN 1000 AND 300000 THEN
    RAISE EXCEPTION 'Claim requires 1–100 rows and a lease of 1000–300000 milliseconds' USING ERRCODE = '22023';
  END IF;

  eligibility_time := clock_timestamp();
  SELECT array_agg(candidate.event_id) INTO candidates
  FROM (
    SELECT e.event_id FROM finops.outbox_event e
    WHERE e.published_at IS NULL
      AND (e.expires_at IS NULL OR NOT finops.outbox_lease_active(e.expires_at, eligibility_time))
      AND e.recording_xid IS DISTINCT FROM pg_current_xact_id_if_assigned()
    ORDER BY e.recorded_at, e.event_id
    LIMIT batch_size
    FOR NO KEY UPDATE SKIP LOCKED
  ) candidate;

  lease_deadline := clock_timestamp() + lease_ms * interval '1 millisecond';
  RETURN QUERY
  WITH claimed AS (
    UPDATE finops.outbox_event e
    SET lease_token = gen_random_uuid(), expires_at = lease_deadline
    WHERE e.event_id = ANY(candidates)
    RETURNING e.*
  )
  SELECT c.event_id, c.event_type, c.schema_version, c.transfer_id, c.occurred_at, c.lease_token, c.expires_at
  FROM claimed c ORDER BY c.recorded_at, c.event_id;
END;
$$;

CREATE FUNCTION finops.acknowledge_outbox_event(target_event uuid, claim_token uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  current_claim finops.outbox_event%ROWTYPE;
  checked_at timestamptz;
BEGIN
  SELECT * INTO current_claim FROM finops.outbox_event WHERE event_id = target_event FOR NO KEY UPDATE;
  checked_at := clock_timestamp();
  IF NOT FOUND OR claim_token IS NULL OR current_claim.lease_token IS DISTINCT FROM claim_token
    OR NOT finops.outbox_lease_active(current_claim.expires_at, checked_at) THEN
    RETURN false;
  END IF;

  UPDATE finops.outbox_event
  SET published_at = checked_at, lease_token = NULL, expires_at = NULL
  WHERE event_id = target_event;
  RETURN true;
END;
$$;

REVOKE ALL ON FUNCTION finops.claim_outbox_events(integer, integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION finops.acknowledge_outbox_event(uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION finops.outbox_lease_active(timestamptz, timestamptz) FROM PUBLIC;
