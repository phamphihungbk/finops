SET LOCAL lock_timeout = '5s';
LOCK TABLE finops.payment, finops.journal_entry IN SHARE ROW EXCLUSIVE MODE;

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM finops.payment WHERE lifecycle <> 'CREATED') THEN
    RAISE EXCEPTION 'Resolve submitted payments before enabling reservations';
  END IF;
END;
$$;

ALTER TABLE finops.payment DROP CONSTRAINT payment_lifecycle_check;
-- SETTLED is a fixture state until the production settlement operation exists.
ALTER TABLE finops.payment ADD CONSTRAINT payment_lifecycle_check
  CHECK (lifecycle IN ('CREATED', 'RESERVED', 'CANCELLED', 'SUBMISSION_STARTED', 'SETTLED'));
ALTER TABLE finops.payment ADD CONSTRAINT payment_before_submission_without_evidence CHECK (
  lifecycle NOT IN ('RESERVED', 'CANCELLED') OR (provider_revision IS NULL AND ambiguous_attempt IS NULL)
);

CREATE TABLE finops.ledger_hold (
  payment_id uuid PRIMARY KEY REFERENCES finops.payment(id),
  ledger_account_id uuid NOT NULL REFERENCES finops.ledger_account(id),
  currency varchar(3) NOT NULL,
  amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  status text NOT NULL CHECK (status IN ('ACTIVE', 'RELEASED', 'CONSUMED')),
  created_at timestamptz NOT NULL,
  updated_at timestamptz NOT NULL CHECK (updated_at >= created_at),
  consumption_journal_id uuid UNIQUE REFERENCES finops.journal_entry(id),
  CHECK ((status = 'CONSUMED') = (consumption_journal_id IS NOT NULL))
);
CREATE INDEX ledger_hold_active_by_account ON finops.ledger_hold(ledger_account_id) WHERE status = 'ACTIVE';

CREATE FUNCTION finops.guard_ledger_hold() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  booked bigint;
  held numeric;
BEGIN
  IF TG_OP IN ('DELETE', 'TRUNCATE') THEN
    RAISE EXCEPTION 'Hold history cannot be removed' USING ERRCODE = '23514';
  END IF;
  IF current_setting('transaction_isolation') <> 'read committed' THEN
    RAISE EXCEPTION 'Hold writes require Read Committed' USING ERRCODE = '25001';
  END IF;
  SELECT booked_minor INTO STRICT booked FROM finops.ledger_account_balance
    WHERE ledger_account_id = NEW.ledger_account_id FOR UPDATE;
  IF TG_OP = 'INSERT' THEN
    IF NEW.status <> 'ACTIVE' THEN
      RAISE EXCEPTION 'A hold must start active' USING ERRCODE = '23514';
    END IF;
    SELECT coalesce(sum(amount_minor), 0) INTO held FROM finops.ledger_hold
      WHERE ledger_account_id = NEW.ledger_account_id AND status = 'ACTIVE';
    IF booked::numeric < held + NEW.amount_minor THEN
      RAISE EXCEPTION 'Insufficient funds for hold' USING ERRCODE = '23514';
    END IF;
  ELSIF OLD.status <> 'ACTIVE' OR NEW.status NOT IN ('RELEASED', 'CONSUMED')
    OR (to_jsonb(OLD) - ARRAY['status', 'updated_at', 'consumption_journal_id'])
       IS DISTINCT FROM (to_jsonb(NEW) - ARRAY['status', 'updated_at', 'consumption_journal_id']) THEN
    RAISE EXCEPTION 'Illegal hold mutation' USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_hold_guard BEFORE INSERT OR UPDATE OR DELETE ON finops.ledger_hold
  FOR EACH ROW EXECUTE FUNCTION finops.guard_ledger_hold();
CREATE TRIGGER ledger_hold_no_truncate BEFORE TRUNCATE ON finops.ledger_hold
  FOR EACH STATEMENT EXECUTE FUNCTION finops.guard_ledger_hold();

CREATE FUNCTION finops.verify_payment_hold_pair() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  target_id uuid;
  intent finops.payment%ROWTYPE;
  hold finops.ledger_hold%ROWTYPE;
  expected_status text;
BEGIN
  IF TG_TABLE_NAME = 'payment' THEN
    target_id := NEW.id;
  ELSE
    target_id := NEW.payment_id;
  END IF;
  SELECT * INTO STRICT intent FROM finops.payment WHERE id = target_id;
  SELECT * INTO hold FROM finops.ledger_hold WHERE payment_id = target_id;
  expected_status := CASE intent.lifecycle
    WHEN 'RESERVED' THEN 'ACTIVE'
    WHEN 'CANCELLED' THEN 'RELEASED'
    WHEN 'SUBMISSION_STARTED' THEN 'ACTIVE'
    WHEN 'SETTLED' THEN 'CONSUMED'
    ELSE NULL END;
  IF hold.status IS DISTINCT FROM expected_status OR (
    hold.payment_id IS NOT NULL AND (
      hold.amount_minor <> intent.amount_minor OR hold.currency <> intent.currency OR NOT EXISTS (
        SELECT 1 FROM finops.ledger_account a WHERE a.id = hold.ledger_account_id
          AND a.customer_account_id = intent.source_account_id AND a.currency = intent.currency
          AND a.purpose = 'CUSTOMER_DEPOSIT'
      )
    )
  ) THEN
    RAISE EXCEPTION 'Payment and hold must commit in matching states' USING ERRCODE = '23514';
  END IF;
  IF hold.status = 'CONSUMED' AND (
    intent.provider_outcome IS DISTINCT FROM 'SUCCEEDED' OR NOT EXISTS (
      SELECT 1 FROM finops.journal_entry j
      JOIN finops.ledger_posting p ON p.journal_entry_id = j.id
        AND p.ledger_account_id = hold.ledger_account_id
      WHERE j.id = hold.consumption_journal_id AND j.sealed
        AND j.source_type = 'PAYMENT_SETTLEMENT' AND j.business_reference = target_id
        AND j.currency = hold.currency
      GROUP BY j.id
      HAVING count(*) = 1 AND bool_and(p.direction = 'DEBIT' AND p.amount_minor = hold.amount_minor)
    )
  ) THEN
    RAISE EXCEPTION 'Hold consumption requires a matching sealed settlement debit' USING ERRCODE = '23514';
  END IF;
  RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER payment_requires_matching_hold AFTER INSERT OR UPDATE ON finops.payment
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION finops.verify_payment_hold_pair();
CREATE CONSTRAINT TRIGGER hold_requires_matching_payment AFTER INSERT OR UPDATE ON finops.ledger_hold
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION finops.verify_payment_hold_pair();

CREATE FUNCTION finops.change_balance_reservation(target_id uuid, actor uuid, expected_version bigint, operation text)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  source_id uuid;
  source_row finops.account%ROWTYPE;
  intent finops.payment%ROWTYPE;
  liability uuid;
  booked bigint;
  held numeric;
  changed_at timestamptz;
BEGIN
  IF target_id IS NULL OR actor IS NULL OR expected_version IS NULL OR expected_version < 0
    OR operation IS NULL OR operation NOT IN ('RESERVE', 'CANCEL') THEN
    RETURN 'INVALID_INPUT';
  END IF;
  IF current_setting('transaction_isolation') <> 'read committed' THEN
    RAISE EXCEPTION 'Reservation writes require Read Committed' USING ERRCODE = '25001';
  END IF;
  SELECT source_account_id INTO source_id FROM finops.payment WHERE id = target_id AND initiated_by = actor;
  SELECT * INTO source_row FROM finops.account WHERE id = source_id AND customer_id = actor FOR UPDATE;
  IF NOT FOUND THEN
    RETURN 'SOURCE_UNAVAILABLE';
  END IF;

  SELECT id INTO liability FROM finops.ledger_account
    WHERE customer_account_id = source_id AND purpose = 'CUSTOMER_DEPOSIT';
  IF liability IS NOT NULL THEN
    SELECT booked_minor INTO STRICT booked FROM finops.ledger_account_balance
      WHERE ledger_account_id = liability FOR UPDATE;
  END IF;

  SELECT * INTO intent FROM finops.payment WHERE id = target_id AND initiated_by = actor
    AND source_account_id = source_id FOR NO KEY UPDATE;
  IF NOT FOUND THEN
    RETURN 'SOURCE_UNAVAILABLE';
  END IF;
  IF operation = 'RESERVE' AND intent.lifecycle = 'RESERVED' THEN
    RETURN 'ALREADY_RESERVED';
  ELSIF operation = 'CANCEL' AND intent.lifecycle = 'CANCELLED' THEN
    RETURN 'ALREADY_CANCELLED';
  END IF;
  IF (operation = 'RESERVE' AND intent.lifecycle <> 'CREATED')
    OR (operation = 'CANCEL' AND intent.lifecycle <> 'RESERVED') THEN
    RETURN 'ILLEGAL_TRANSITION';
  END IF;
  IF intent.version <> expected_version THEN
    RETURN 'STALE_VERSION';
  END IF;

  changed_at := greatest(clock_timestamp(), intent.updated_at);
  IF operation = 'RESERVE' THEN
    IF source_row.status <> 'ACTIVE' OR source_row.currency <> intent.currency THEN
      RETURN 'SOURCE_INELIGIBLE';
    END IF;
    SELECT coalesce(sum(amount_minor), 0) INTO held FROM finops.ledger_hold
      WHERE ledger_account_id = liability AND status = 'ACTIVE';
    IF liability IS NULL OR booked::numeric - held < intent.amount_minor THEN
      RETURN 'INSUFFICIENT_FUNDS';
    END IF;
    INSERT INTO finops.ledger_hold(payment_id, ledger_account_id, currency, amount_minor, status, created_at, updated_at)
      VALUES (target_id, liability, intent.currency, intent.amount_minor, 'ACTIVE', changed_at, changed_at);
    UPDATE finops.payment SET lifecycle = 'RESERVED', version = version + 1, updated_at = changed_at WHERE id = target_id;
    RETURN 'RESERVED';
  END IF;
  UPDATE finops.ledger_hold SET status = 'RELEASED', updated_at = greatest(updated_at, changed_at)
    WHERE payment_id = target_id AND status = 'ACTIVE';
  IF NOT FOUND THEN
    RAISE EXCEPTION 'Reserved payment requires an active hold' USING ERRCODE = '23514';
  END IF;
  UPDATE finops.payment SET lifecycle = 'CANCELLED', version = version + 1, updated_at = changed_at WHERE id = target_id;
  RETURN 'CANCELLED';
END;
$$;

REVOKE ALL ON FUNCTION finops.guard_ledger_hold(), finops.verify_payment_hold_pair(),
  finops.change_balance_reservation(uuid, uuid, bigint, text) FROM PUBLIC;

CREATE OR REPLACE FUNCTION finops.apply_journal_balance_deltas()RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  movement record;
  booked bigint;
  held numeric;
  next_booked bigint;
BEGIN
  FOR movement IN
    SELECT p.ledger_account_id, a.purpose,
           sum(CASE
             WHEN (a.classification = 'ASSET' AND p.direction = 'DEBIT')
               OR (a.classification = 'LIABILITY' AND p.direction = 'CREDIT')
             THEN p.amount_minor ELSE -p.amount_minor
           END) AS delta
    FROM finops.ledger_posting p
    JOIN finops.ledger_account a ON a.id = p.ledger_account_id
    WHERE p.journal_entry_id = NEW.id
    GROUP BY p.ledger_account_id, a.purpose
    ORDER BY p.ledger_account_id
  LOOP
    SELECT booked_minor INTO booked
    FROM finops.ledger_account_balance WHERE ledger_account_id = movement.ledger_account_id
    FOR UPDATE;
    IF NOT FOUND THEN
      RAISE EXCEPTION 'Ledger account balance projection is missing' USING ERRCODE = '23514';
    END IF;
    IF movement.delta <> 0 THEN
      next_booked := finops.checked_booked_minor(booked::numeric + movement.delta, movement.purpose);
      IF movement.purpose = 'CUSTOMER_DEPOSIT' AND movement.delta < 0 THEN
        IF current_setting('transaction_isolation') <> 'read committed' THEN
          RAISE EXCEPTION 'Customer debits require Read Committed' USING ERRCODE = '25001';
        END IF;
        -- A fresh statement after the row lock observes a preceding writer's active holds.
        SELECT coalesce(sum(amount_minor), 0) INTO held FROM finops.ledger_hold
          WHERE ledger_account_id = movement.ledger_account_id AND status = 'ACTIVE';
        IF next_booked::numeric < held THEN
          RAISE EXCEPTION 'Debit would spend reserved funds' USING ERRCODE = '23514';
        END IF;
      END IF;
      UPDATE finops.ledger_account_balance
      SET booked_minor = next_booked,
          updated_at = clock_timestamp()
      WHERE ledger_account_id = movement.ledger_account_id;
    END IF;
  END LOOP;
  RETURN NULL;
END;
$$;
