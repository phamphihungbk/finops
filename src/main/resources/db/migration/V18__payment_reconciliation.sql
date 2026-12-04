CREATE SCHEMA finops_reconciliation;
REVOKE ALL ON SCHEMA finops_reconciliation FROM PUBLIC;

CREATE TABLE finops.payment_dispatch_timing (
  payment_id uuid PRIMARY KEY REFERENCES finops.payment(id),
  started_at timestamptz NOT NULL,
  deadline timestamptz NOT NULL,
  closed_at timestamptz
);
REVOKE ALL ON finops.payment_dispatch_timing FROM PUBLIC;

CREATE FUNCTION finops.capture_payment_dispatch_timing() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.kind = 'OUTCOME' AND NEW.dispatch_until IS NOT NULL THEN
      INSERT INTO finops.payment_dispatch_timing VALUES (NEW.payment_id, clock_timestamp(), NEW.dispatch_until);
    END IF;
  ELSIF NEW.dispatch_until IS DISTINCT FROM OLD.dispatch_until THEN
    UPDATE finops.payment_dispatch_timing
      SET deadline = coalesce(NEW.dispatch_until, deadline),
          closed_at = CASE WHEN NEW.dispatch_until IS NULL THEN clock_timestamp() ELSE closed_at END
      WHERE payment_id = NEW.payment_id;
  END IF;
  RETURN NULL;
END;
$$;
REVOKE ALL ON FUNCTION finops.capture_payment_dispatch_timing() FROM PUBLIC;
CREATE TRIGGER reconciliation_records_dispatch_timing
AFTER INSERT OR UPDATE OF dispatch_until ON finops.payment_recovery
FOR EACH ROW EXECUTE FUNCTION finops.capture_payment_dispatch_timing();

CREATE TABLE finops_reconciliation.run (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  actor name NOT NULL DEFAULT session_user,
  instance uuid NOT NULL,
  window_start timestamptz NOT NULL,
  window_end timestamptz NOT NULL,
  stage text NOT NULL DEFAULT 'MANIFEST' CHECK (stage IN ('MANIFEST', 'PAGES', 'CAPTURE', 'KEYS', 'COMPLETE')),
  manifest jsonb,
  cursor text,
  internal_capture jsonb,
  internal_order bigint,
  internal_at timestamptz,
  comparison jsonb,
  comparison_version smallint NOT NULL DEFAULT 1,
  started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  CHECK (window_start < window_end)
);
CREATE SEQUENCE finops_reconciliation.capture_order;

CREATE TABLE finops_reconciliation.page (
  run_id uuid NOT NULL REFERENCES finops_reconciliation.run(id),
  kind text NOT NULL CHECK (kind IN ('WINDOW', 'KEYS')),
  request text NOT NULL,
  body jsonb NOT NULL,
  PRIMARY KEY (run_id, kind, request)
);
CREATE TABLE finops_reconciliation.coverage_gap (
  run_id uuid NOT NULL REFERENCES finops_reconciliation.run(id),
  scope text NOT NULL,
  detail text NOT NULL,
  PRIMARY KEY (run_id, scope, detail)
);
CREATE TABLE finops_reconciliation.finding (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  instance uuid NOT NULL,
  request_id uuid NOT NULL,
  kind text NOT NULL,
  state text NOT NULL CHECK (state IN ('PROVISIONAL', 'CONFIRMED', 'CLEAR')),
  provider_order bigint NOT NULL,
  internal_order bigint NOT NULL,
  UNIQUE (instance, request_id, kind)
);
CREATE TABLE finops_reconciliation.finding_transition (
  finding_id bigint NOT NULL REFERENCES finops_reconciliation.finding(id),
  run_id uuid NOT NULL REFERENCES finops_reconciliation.run(id),
  state text NOT NULL,
  recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  PRIMARY KEY (finding_id, run_id)
);

CREATE FUNCTION finops_reconciliation.open_run(pin uuid, starts timestamptz, ends timestamptz) RETURNS uuid
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  INSERT INTO finops_reconciliation.run(instance, window_start, window_end)
    VALUES (pin, starts, ends) RETURNING id
$$;

CREATE FUNCTION finops_reconciliation.read_run(target uuid) RETURNS jsonb
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT to_jsonb(r) || jsonb_build_object(
    'pages', coalesce((SELECT jsonb_agg(to_jsonb(p) ORDER BY p.kind, p.request)
      FROM finops_reconciliation.page p WHERE p.run_id = r.id), '[]'::jsonb),
    'gaps', coalesce((SELECT jsonb_agg(to_jsonb(g) ORDER BY g.scope, g.detail)
      FROM finops_reconciliation.coverage_gap g WHERE g.run_id = r.id), '[]'::jsonb))
  FROM finops_reconciliation.run r WHERE r.id = target
$$;

CREATE FUNCTION finops_reconciliation.save_manifest(target uuid, document jsonb) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  UPDATE finops_reconciliation.run
    SET manifest = document, cursor = (document->>'snapshot') || ':0', stage = 'PAGES'
    WHERE id = target AND stage = 'MANIFEST' AND instance = (document->>'instance')::uuid
      AND window_start = (document->'window'->>'start')::timestamptz
      AND window_end = (document->'window'->>'end')::timestamptz;
  RETURN FOUND;
END
$$;

CREATE FUNCTION finops_reconciliation.save_page(target uuid, scope text, wanted text, document jsonb) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  item finops_reconciliation.run%ROWTYPE;
  old_body jsonb;
BEGIN
  SELECT * INTO STRICT item FROM finops_reconciliation.run WHERE id = target FOR UPDATE;
  SELECT body INTO old_body FROM finops_reconciliation.page WHERE run_id = target AND kind = scope AND request = wanted;
  IF FOUND THEN
    IF old_body = document THEN RETURN 'ALREADY_SAVED'; END IF;
    IF item.stage = 'COMPLETE' THEN RETURN 'CHANGED_CONTENTS'; END IF;
    INSERT INTO finops_reconciliation.coverage_gap VALUES (target, scope, 'SNAPSHOT_INTEGRITY') ON CONFLICT DO NOTHING;
    IF item.stage = 'PAGES' THEN UPDATE finops_reconciliation.run SET stage = 'CAPTURE' WHERE id = target; END IF;
    RETURN 'CHANGED_CONTENTS';
  END IF;
  IF (item.manifest->>'snapshot') IS DISTINCT FROM (document->>'snapshot')
    OR item.instance IS DISTINCT FROM (document->>'instance')::uuid OR wanted IS DISTINCT FROM document->>'cursor'
    OR NOT coalesce((scope = 'WINDOW' AND item.stage = 'PAGES' AND item.cursor = wanted)
      OR (scope = 'KEYS' AND item.stage = 'KEYS'), false) THEN
    RETURN 'STALE_CHECKPOINT';
  END IF;
  INSERT INTO finops_reconciliation.page VALUES (target, scope, wanted, document);
  IF scope = 'WINDOW' THEN
    UPDATE finops_reconciliation.run SET cursor = document->>'next',
      stage = CASE WHEN document->>'next' IS NULL THEN 'CAPTURE' ELSE 'PAGES' END WHERE id = target;
  END IF;
  RETURN 'SAVED';
END
$$;

CREATE FUNCTION finops_reconciliation.record_gap(target uuid, scope text, reason text, stop_paging boolean DEFAULT false)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  PERFORM 1 FROM finops_reconciliation.run WHERE id = target AND stage <> 'COMPLETE' FOR UPDATE;
  IF NOT FOUND THEN RETURN false; END IF;
  INSERT INTO finops_reconciliation.coverage_gap VALUES (target, scope, reason) ON CONFLICT DO NOTHING;
  IF stop_paging THEN
    UPDATE finops_reconciliation.run SET stage = 'CAPTURE' WHERE id = target AND stage IN ('MANIFEST', 'PAGES');
  END IF;
  RETURN true;
END
$$;

CREATE FUNCTION finops_reconciliation.freeze_internal(target uuid, row_limit integer) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  item finops_reconciliation.run%ROWTYPE;
  captured jsonb;
BEGIN
  SELECT * INTO STRICT item FROM finops_reconciliation.run WHERE id = target FOR UPDATE;
  IF item.stage <> 'CAPTURE' THEN RETURN false; END IF;
  IF row_limit <= 0 THEN RAISE EXCEPTION 'Invalid capture limit' USING ERRCODE = '22023'; END IF;
  PERFORM pg_advisory_xact_lock(hashtextextended(item.instance::text, 61));

  -- One statement captures current Payment facts, the evidence and application, and the ordering metadata.
  WITH requested AS (
    SELECT DISTINCT (r->>'requestId')::uuid AS id FROM finops_reconciliation.page p
      CROSS JOIN LATERAL jsonb_array_elements(p.body->'rows') r
      WHERE p.run_id = target AND p.kind = 'WINDOW'
  ), selected AS (
    SELECT p.provider_request_id AS request_id, p.beneficiary_reference AS beneficiary,
      p.amount_minor, p.currency, p.provider_outcome AS outcome, p.provider_revision AS revision,
      p.lifecycle, p.version, a.payment_id IS NOT NULL AS applied,
      t.started_at, least(t.closed_at, t.deadline) AS ended_at
    FROM finops.payment p LEFT JOIN finops.payment_dispatch_timing t ON t.payment_id = p.id
      LEFT JOIN finops.payment_application a ON a.payment_id = p.id
    WHERE p.simulator_instance_id = item.instance AND
      (p.provider_request_id IN (SELECT id FROM requested)
       OR (t.started_at >= item.window_start AND t.started_at < item.window_end)
       OR (t.started_at IS NULL AND p.lifecycle IN ('SUBMISSION_STARTED', 'SETTLED', 'REJECTED', 'REVERSED')))
    ORDER BY p.provider_request_id LIMIT row_limit + 1
  )
  UPDATE finops_reconciliation.run SET stage = 'KEYS',
    internal_capture = coalesce((SELECT jsonb_agg(to_jsonb(s) ORDER BY s.request_id) FROM selected s), '[]'::jsonb),
    internal_at = clock_timestamp(), internal_order = nextval('finops_reconciliation.capture_order')
    WHERE id = target RETURNING internal_capture INTO captured;
  IF jsonb_array_length(captured) > row_limit THEN
    UPDATE finops_reconciliation.run SET internal_capture = captured - row_limit WHERE id = target;
    INSERT INTO finops_reconciliation.coverage_gap VALUES (target, 'INTERNAL', 'RECORD_LIMIT') ON CONFLICT DO NOTHING;
  END IF;
  RETURN true;
END
$$;

CREATE FUNCTION finops_reconciliation.publish(target uuid, observations jsonb) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  item finops_reconciliation.run%ROWTYPE;
  source_order bigint;
  observed record;
  saved finops_reconciliation.finding%ROWTYPE;
BEGIN
  SELECT * INTO STRICT item FROM finops_reconciliation.run WHERE id = target FOR UPDATE;
  IF item.stage <> 'KEYS' THEN RETURN false; END IF;
  source_order := coalesce((item.manifest->>'order')::bigint, 0);
  FOR observed IN SELECT * FROM jsonb_to_recordset(observations)
    AS x(request uuid, kind text, state text) ORDER BY request, kind
  LOOP
    INSERT INTO finops_reconciliation.finding(instance, request_id, kind, state, provider_order, internal_order)
      SELECT item.instance, observed.request, observed.kind, observed.state, source_order, item.internal_order
      WHERE observed.state <> 'CLEAR'
      ON CONFLICT (instance, request_id, kind) DO NOTHING RETURNING * INTO saved;
    IF FOUND THEN
      INSERT INTO finops_reconciliation.finding_transition(finding_id, run_id, state)
        VALUES (saved.id, target, observed.state);
      CONTINUE;
    END IF;
    SELECT * INTO saved FROM finops_reconciliation.finding
      WHERE instance = item.instance AND request_id = observed.request AND kind = observed.kind FOR UPDATE;
    IF FOUND AND source_order >= saved.provider_order AND item.internal_order >= saved.internal_order
      AND (source_order > saved.provider_order OR item.internal_order > saved.internal_order)
      AND (observed.state <> 'PROVISIONAL' OR saved.state = 'PROVISIONAL') THEN
      UPDATE finops_reconciliation.finding SET state = observed.state, provider_order = source_order,
        internal_order = item.internal_order WHERE id = saved.id;
      IF saved.state <> observed.state THEN
        INSERT INTO finops_reconciliation.finding_transition(finding_id, run_id, state)
          VALUES (saved.id, target, observed.state);
      END IF;
    END IF;
  END LOOP;
  UPDATE finops_reconciliation.run SET stage = 'COMPLETE', comparison = observations WHERE id = target;
  RETURN true;
END
$$;
