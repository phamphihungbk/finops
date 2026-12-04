CREATE EXTENSION IF NOT EXISTS pgcrypto WITH SCHEMA public;
CREATE SCHEMA finops_risk;
REVOKE ALL ON SCHEMA finops_risk FROM PUBLIC;

CREATE TABLE finops_risk.activation (
  singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
  starts_at timestamptz CHECK (starts_at = date_trunc('day', starts_at, 'UTC')),
  paused boolean NOT NULL DEFAULT false,
  activated boolean NOT NULL DEFAULT false CHECK (NOT activated OR starts_at IS NOT NULL)
);
INSERT INTO finops_risk.activation DEFAULT VALUES;

CREATE TABLE finops_risk.activation_audit (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  actor name NOT NULL DEFAULT session_user,
  starts_at timestamptz NOT NULL,
  paused boolean NOT NULL,
  recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE finops_risk.policy_version (
  version bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  currency text NOT NULL CHECK (currency IN ('EUR', 'JPY', 'KWD')),
  per_transaction bigint NOT NULL CHECK (per_transaction > 0),
  daily bigint NOT NULL CHECK (daily > 0),
  actor name NOT NULL DEFAULT session_user,
  recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  UNIQUE (currency, version)
);
CREATE TABLE finops_risk.policy_head (
  currency text PRIMARY KEY,
  version bigint NOT NULL,
  FOREIGN KEY (currency, version) REFERENCES finops_risk.policy_version(currency, version)
);
CREATE TABLE finops_risk.verifier_key (
  id uuid PRIMARY KEY,
  material bytea NOT NULL CHECK (octet_length(material) >= 32),
  verify_until timestamptz,
  revoked boolean NOT NULL DEFAULT false
);
CREATE TABLE finops_risk.key_audit (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  key_id uuid NOT NULL REFERENCES finops_risk.verifier_key(id),
  action text NOT NULL CHECK (action IN ('PROVISION', 'RETIRE', 'REVOKE')),
  actor name NOT NULL DEFAULT session_user,
  recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE finops_risk.required_admission (
  kind text NOT NULL CHECK (kind IN ('TRANSFER', 'RESERVATION')),
  operation_id uuid NOT NULL,
  transaction_id xid8 NOT NULL DEFAULT pg_current_xact_id(),
  PRIMARY KEY (kind, operation_id)
);
CREATE TABLE finops_risk.daily_usage (
  customer_id uuid NOT NULL,
  currency text NOT NULL,
  budget_day date NOT NULL,
  used_minor bigint NOT NULL CHECK (used_minor > 0),
  PRIMARY KEY (customer_id, currency, budget_day)
);
CREATE TABLE finops_risk.charge (
  kind text NOT NULL,
  operation_id uuid NOT NULL,
  customer_id uuid NOT NULL,
  currency text NOT NULL,
  amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  budget_day date NOT NULL,
  admitted_at timestamptz NOT NULL,
  policy_version bigint NOT NULL,
  decision_id uuid NOT NULL UNIQUE,
  key_id uuid NOT NULL REFERENCES finops_risk.verifier_key(id),
  PRIMARY KEY (kind, operation_id),
  FOREIGN KEY (kind, operation_id) REFERENCES finops_risk.required_admission(kind, operation_id),
  FOREIGN KEY (currency, policy_version) REFERENCES finops_risk.policy_version(currency, version),
  CHECK (budget_day = (admitted_at AT TIME ZONE 'UTC')::date)
);

CREATE FUNCTION finops_risk.risk_now() RETURNS timestamptz
LANGUAGE sql VOLATILE SET search_path = pg_catalog, pg_temp AS $$ SELECT clock_timestamp() $$;

CREATE FUNCTION finops_risk.set_activation(boundary timestamptz, pause_writes boolean) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  prior finops_risk.activation%ROWTYPE;
BEGIN
  SELECT * INTO STRICT prior FROM finops_risk.activation WHERE singleton FOR UPDATE;
  IF boundary IS NULL OR pause_writes IS NULL OR boundary <> date_trunc('day', boundary, 'UTC')
    OR (prior.starts_at IS NOT NULL AND prior.starts_at <> boundary)
    OR (prior.starts_at IS NULL AND (boundary <= finops_risk.risk_now() OR NOT pause_writes))
    OR (NOT pause_writes AND NOT prior.activated AND finops_risk.risk_now() < boundary) THEN
    RAISE EXCEPTION 'Invalid risk cutover state' USING ERRCODE = '22023';
  END IF;
  UPDATE finops_risk.activation SET starts_at = boundary, paused = pause_writes,
    activated = prior.activated OR NOT pause_writes WHERE singleton;
  INSERT INTO finops_risk.activation_audit(starts_at, paused) VALUES (boundary, pause_writes);
END
$$;

CREATE FUNCTION finops_risk.set_policy(code text, each_cap bigint, day_cap bigint) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  changed bigint;
BEGIN
  PERFORM pg_advisory_xact_lock(hashtextextended(code, 6201));
  INSERT INTO finops_risk.policy_version(currency, per_transaction, daily) VALUES (code, each_cap, day_cap)
    RETURNING version INTO changed;
  INSERT INTO finops_risk.policy_head VALUES (code, changed)
    ON CONFLICT (currency) DO UPDATE SET version = EXCLUDED.version;
  RETURN changed;
END
$$;

CREATE FUNCTION finops_risk.provision_key(key_id uuid, secret bytea) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  INSERT INTO finops_risk.verifier_key(id, material) VALUES (key_id, secret);
  INSERT INTO finops_risk.key_audit(key_id, action) VALUES (key_id, 'PROVISION');
END
$$;

CREATE FUNCTION finops_risk.change_key(key_id uuid, revoke_now boolean, end_at timestamptz) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  IF revoke_now IS NULL OR (NOT revoke_now AND end_at IS NULL) THEN
    RAISE EXCEPTION 'Invalid key operation' USING ERRCODE = '22023';
  END IF;
  UPDATE finops_risk.verifier_key SET revoked = revoked OR revoke_now,
    verify_until = least(verify_until, end_at) WHERE id = key_id;
  IF NOT FOUND THEN RAISE EXCEPTION 'Unknown key' USING ERRCODE = '22023'; END IF;
  INSERT INTO finops_risk.key_audit(key_id, action)
    VALUES (key_id, CASE WHEN revoke_now THEN 'REVOKE' ELSE 'RETIRE' END);
END
$$;

CREATE FUNCTION finops_risk.is_active() RETURNS boolean
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT activated FROM finops_risk.activation WHERE singleton
$$;

CREATE FUNCTION finops_risk.approval_expired(expires_ms bigint) RETURNS boolean
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT expires_ms <= floor(extract(epoch FROM finops_risk.risk_now()) * 1000)
$$;

-- Length prefixes count UTF-8 bytes. The domain field keeps these fingerprints separate from replay digests.
CREATE FUNCTION finops_risk.frame(VARIADIC fields text[]) RETURNS bytea
LANGUAGE sql IMMUTABLE STRICT SET search_path = pg_catalog, pg_temp AS $$
  SELECT convert_to(string_agg(octet_length(convert_to(f, 'UTF8'))::text || ':' || f, '' ORDER BY n), 'UTF8')
  FROM unnest(fields) WITH ORDINALITY AS x(f,n)
  HAVING count(f) = cardinality(fields)
$$;

CREATE FUNCTION finops_risk.transfer_fingerprint(t finops.transfer) RETURNS text
LANGUAGE sql IMMUTABLE STRICT SET search_path = pg_catalog, pg_temp AS $$
  SELECT encode(sha256(finops_risk.frame('finops-risk-command-v1', 'TRANSFER', t.initiated_by::text,
    t.source_account_id::text, t.destination_account_id::text, t.amount_minor::text, t.currency,
    t.business_reference::text, t.idempotency_key::text)), 'hex')
$$;

CREATE FUNCTION finops_risk.reservation_fingerprint(p finops.payment) RETURNS text
LANGUAGE sql IMMUTABLE STRICT SET search_path = pg_catalog, pg_temp AS $$
  SELECT encode(sha256(finops_risk.frame('finops-risk-command-v1', 'RESERVATION', p.initiated_by::text,
    p.id::text, p.source_account_id::text, p.amount_minor::text, p.currency, p.beneficiary_reference)), 'hex')
$$;

-- Acquire Account locks before the transfer insert can acquire its foreign-key locks.
CREATE FUNCTION finops_risk.lock_transfer_accounts() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  active boolean;
BEGIN
  PERFORM id FROM finops.account WHERE id IN (NEW.source_account_id, NEW.destination_account_id)
    ORDER BY id FOR UPDATE;
  SELECT activated INTO STRICT active FROM finops_risk.activation WHERE singleton FOR SHARE;
  IF active AND (NOT EXISTS (SELECT 1 FROM finops.account WHERE id = NEW.source_account_id AND
    customer_id = NEW.initiated_by AND status = 'ACTIVE' AND currency = NEW.currency)
    OR NOT EXISTS (SELECT 1 FROM finops.account WHERE id = NEW.destination_account_id AND
    status = 'ACTIVE' AND currency = NEW.currency)) THEN
    RAISE EXCEPTION 'Transfer accounts are ineligible' USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END
$$;
CREATE TRIGGER risk_lock_transfer_accounts BEFORE INSERT ON finops.transfer
  FOR EACH ROW EXECUTE FUNCTION finops_risk.lock_transfer_accounts();

CREATE FUNCTION finops_risk.prepare_admission() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  gate finops_risk.activation%ROWTYPE;
BEGIN
  SELECT * INTO STRICT gate FROM finops_risk.activation WHERE singleton FOR SHARE;
  IF gate.paused THEN RAISE EXCEPTION 'Risk authorization is paused' USING ERRCODE = 'FR004'; END IF;
  IF NOT gate.activated THEN RETURN NEW; END IF;
  IF TG_TABLE_NAME = 'transfer' THEN
    INSERT INTO finops_risk.required_admission(kind, operation_id) VALUES ('TRANSFER', NEW.id);
  ELSE
    INSERT INTO finops_risk.required_admission(kind, operation_id) VALUES ('RESERVATION', NEW.payment_id);
  END IF;
  RETURN NEW;
END
$$;

CREATE TRIGGER risk_prepare_transfer AFTER INSERT ON finops.transfer
  FOR EACH ROW EXECUTE FUNCTION finops_risk.prepare_admission();
CREATE TRIGGER risk_prepare_reservation AFTER INSERT ON finops.ledger_hold
  FOR EACH ROW EXECUTE FUNCTION finops_risk.prepare_admission();

CREATE FUNCTION finops_risk.require_prepared_transfer() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  IF finops_risk.is_active() AND NOT EXISTS (
    SELECT 1 FROM finops_risk.required_admission WHERE kind = 'TRANSFER' AND operation_id = NEW.business_reference
      AND transaction_id = pg_current_xact_id()
  ) THEN RAISE EXCEPTION 'Transfer must be prepared before sealing' USING ERRCODE = '23514'; END IF;
  RETURN NEW;
END
$$;

CREATE TRIGGER risk_prepare_before_transfer_seal BEFORE UPDATE OF sealed ON finops.journal_entry
  FOR EACH ROW WHEN (NOT OLD.sealed AND NEW.sealed AND NEW.source_type = 'INTERNAL_TRANSFER')
  EXECUTE FUNCTION finops_risk.require_prepared_transfer();

CREATE FUNCTION finops_risk.require_charge() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  operation_kind text;
  id uuid;
BEGIN
  IF NOT finops_risk.is_active() THEN RETURN NULL; END IF;
  IF TG_TABLE_NAME = 'transfer' THEN operation_kind := 'TRANSFER'; id := NEW.id;
  ELSE operation_kind := 'RESERVATION'; id := NEW.payment_id;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM finops_risk.charge c WHERE c.kind = operation_kind AND c.operation_id = id)
  THEN RAISE EXCEPTION 'Committed authorization requires its risk charge' USING ERRCODE = '23514'; END IF;
  RETURN NULL;
END
$$;
CREATE CONSTRAINT TRIGGER risk_transfer_requires_charge AFTER INSERT ON finops.transfer
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION finops_risk.require_charge();
CREATE CONSTRAINT TRIGGER risk_reservation_requires_charge AFTER INSERT ON finops.ledger_hold
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION finops_risk.require_charge();

CREATE TABLE finops_risk.approval_rules (
  singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
  max_lifetime_ms integer NOT NULL CHECK (max_lifetime_ms BETWEEN 1 AND 120000),
  future_skew_ms integer NOT NULL CHECK (future_skew_ms BETWEEN 0 AND 10000)
);
INSERT INTO finops_risk.approval_rules VALUES (true, 30000, 2000);

CREATE FUNCTION finops_risk.set_approval_rules(lifetime_ms integer, skew_ms integer) RETURNS void
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  UPDATE finops_risk.approval_rules SET max_lifetime_ms = lifetime_ms, future_skew_ms = skew_ms WHERE singleton
$$;

CREATE FUNCTION finops_risk.same_tag(actual bytea, expected bytea) RETURNS boolean
LANGUAGE plpgsql IMMUTABLE STRICT SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  difference integer := 0;
  position integer;
BEGIN
  IF octet_length(actual) <> 32 OR octet_length(expected) <> 32 THEN RETURN false; END IF;
  FOR position IN 0..31 LOOP
    difference := difference | (get_byte(actual, position) # get_byte(expected, position));
  END LOOP;
  RETURN difference = 0;
END
$$;

CREATE FUNCTION finops_risk.authorize(operation_kind text, target uuid, approval jsonb) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  transfer_row finops.transfer%ROWTYPE;
  payment_row finops.payment%ROWTYPE;
  actor uuid;
  code text;
  amount bigint;
  fingerprint text;
  key_row finops_risk.verifier_key%ROWTYPE;
  rules finops_risk.approval_rules%ROWTYPE;
  policy finops_risk.policy_version%ROWTYPE;
  version_id bigint;
  decision uuid;
  key_ref uuid;
  issued bigint;
  expires bigint;
  outcome text;
  authenticated bytea;
  moment timestamptz;
  millis bigint;
  day date;
  used bigint;
BEGIN
  IF current_setting('transaction_isolation') <> 'read committed' THEN
    RAISE EXCEPTION 'Risk authorization requires Read Committed' USING ERRCODE = '25001';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM finops_risk.required_admission a WHERE a.kind = operation_kind AND
    a.operation_id = target AND a.transaction_id = pg_current_xact_id()) THEN
    IF finops_risk.is_active() THEN
      RAISE EXCEPTION 'Risk authorization requires a new prepared operation' USING ERRCODE = '23514';
    END IF;
    RETURN;
  END IF;
  IF operation_kind = 'TRANSFER' THEN
    SELECT * INTO STRICT transfer_row FROM finops.transfer WHERE id = target;
    IF NOT EXISTS (SELECT 1 FROM finops.journal_entry
      WHERE id = transfer_row.journal_entry_id AND sealed AND source_type = 'INTERNAL_TRANSFER'
        AND business_reference = target) THEN
      RAISE EXCEPTION 'Transfer must be sealed before admission' USING ERRCODE = '23514';
    END IF;
    actor := transfer_row.initiated_by;
    code := transfer_row.currency;
    amount := transfer_row.amount_minor;
    fingerprint := finops_risk.transfer_fingerprint(transfer_row);
  ELSE
    SELECT * INTO STRICT payment_row FROM finops.payment WHERE id = target;
    IF payment_row.lifecycle <> 'RESERVED' THEN
      RAISE EXCEPTION 'Payment must reserve before admission' USING ERRCODE = '23514';
    END IF;
    actor := payment_row.initiated_by;
    code := payment_row.currency;
    amount := payment_row.amount_minor;
    fingerprint := finops_risk.reservation_fingerprint(payment_row);
  END IF;

  IF approval IS NULL OR jsonb_typeof(approval) <> 'object' OR approval->>'version' IS DISTINCT FROM '1'
    OR approval->>'kind' IS DISTINCT FROM operation_kind OR approval->>'fingerprint' IS DISTINCT FROM fingerprint
    OR fingerprint IS NULL OR approval->>'currency' IS DISTINCT FROM code
    OR approval->>'amountMinor' IS DISTINCT FROM amount::text
    OR jsonb_typeof(approval->'version') IS DISTINCT FROM 'number'
    OR jsonb_typeof(approval->'amountMinor') IS DISTINCT FROM 'number'
    OR jsonb_typeof(approval->'issuedAtMs') IS DISTINCT FROM 'number'
    OR jsonb_typeof(approval->'expiresAtMs') IS DISTINCT FROM 'number' THEN
    RAISE EXCEPTION 'Risk approval unavailable' USING ERRCODE = 'FR003';
  END IF;
  BEGIN
    decision := (approval->>'decisionId')::uuid;
    key_ref := (approval->>'keyId')::uuid;
    issued := (approval->>'issuedAtMs')::bigint;
    expires := (approval->>'expiresAtMs')::bigint;
    outcome := approval->>'outcome';
    authenticated := decode(approval->>'tag', 'hex');
  EXCEPTION WHEN data_exception THEN
    RAISE EXCEPTION 'Risk approval unavailable' USING ERRCODE = 'FR003';
  END;
  IF num_nulls(decision, key_ref, issued, expires, outcome, authenticated) <> 0 OR outcome NOT IN ('ALLOW', 'DENY')
    OR issued < 0 OR expires <= issued OR octet_length(authenticated) <> 32
    OR (SELECT count(*) FROM jsonb_object_keys(approval)) <> 11 THEN
    RAISE EXCEPTION 'Risk approval unavailable' USING ERRCODE = 'FR003';
  END IF;

  SELECT * INTO rules FROM finops_risk.approval_rules WHERE singleton FOR SHARE;
  SELECT * INTO key_row FROM finops_risk.verifier_key WHERE id = key_ref FOR SHARE;
  IF NOT FOUND OR key_row.revoked OR expires - issued > rules.max_lifetime_ms OR NOT finops_risk.same_tag(
    authenticated, public.hmac(finops_risk.frame('finops-risk-decision-v1', decision::text, key_ref::text,
      operation_kind, amount::text, code, fingerprint, outcome, issued::text, expires::text), key_row.material, 'sha256')
  ) THEN RAISE EXCEPTION 'Risk approval unavailable' USING ERRCODE = 'FR003'; END IF;

  SELECT h.version INTO version_id FROM finops_risk.policy_head h WHERE h.currency = code FOR SHARE;
  SELECT * INTO policy FROM finops_risk.policy_version p WHERE p.version = version_id;
  PERFORM pg_advisory_xact_lock(hashtextextended(actor::text || ':' || code, 6202));
  moment := finops_risk.risk_now();
  millis := floor(extract(epoch FROM moment) * 1000)::bigint;
  day := (moment AT TIME ZONE 'UTC')::date;
  IF issued > millis + rules.future_skew_ms OR key_row.verify_until <= moment THEN
    RAISE EXCEPTION 'Risk approval unavailable' USING ERRCODE = 'FR003';
  END IF;
  IF expires <= millis THEN RAISE EXCEPTION 'Risk approval expired' USING ERRCODE = 'FR005'; END IF;
  IF outcome = 'DENY' THEN RAISE EXCEPTION 'Risk policy denied authorization' USING ERRCODE = 'FR002'; END IF;
  IF policy.version IS NULL THEN RAISE EXCEPTION 'Risk policy unavailable' USING ERRCODE = 'FR003'; END IF;
  SELECT d.used_minor INTO used FROM finops_risk.daily_usage d
    WHERE d.customer_id = actor AND d.currency = code AND d.budget_day = day;
  IF amount > policy.per_transaction OR amount > policy.daily - coalesce(used, 0) THEN
    RAISE EXCEPTION 'Risk limit exceeded' USING ERRCODE = 'FR001';
  END IF;

  BEGIN
    INSERT INTO finops_risk.charge VALUES (operation_kind, target, actor, code, amount, day,
      moment, policy.version, decision, key_ref);
  EXCEPTION WHEN unique_violation THEN
    RAISE EXCEPTION 'Risk approval already charged' USING ERRCODE = 'FR003';
  END;
  INSERT INTO finops_risk.daily_usage AS d VALUES (actor, code, day, amount)
    ON CONFLICT (customer_id, currency, budget_day) DO UPDATE SET used_minor = d.used_minor + EXCLUDED.used_minor;
END
$$;

REVOKE ALL ON ALL TABLES IN SCHEMA finops_risk FROM PUBLIC;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA finops_risk FROM PUBLIC;
