ALTER TABLE finops.payment DROP CONSTRAINT payment_lifecycle_check, DROP CONSTRAINT payment_submission_metadata;
ALTER TABLE finops.payment ADD CONSTRAINT payment_lifecycle_check CHECK (
  lifecycle IN ('CREATED', 'RESERVED', 'CANCELLED', 'SUBMISSION_STARTED', 'SETTLED', 'REJECTED', 'REVERSED')
), ADD CONSTRAINT payment_submission_metadata CHECK (
  (lifecycle IN ('SUBMISSION_STARTED', 'SETTLED', 'REJECTED', 'REVERSED') AND simulator_instance_id IS NOT NULL
    AND submission_fence_hash IS NOT NULL AND submission_attempt > 0)
  OR (lifecycle NOT IN ('SUBMISSION_STARTED', 'SETTLED', 'REJECTED', 'REVERSED') AND simulator_instance_id IS NULL
    AND submission_fence_hash IS NULL AND submission_attempt = 0)
);

ALTER TABLE finops.journal_entry DROP CONSTRAINT journal_entry_source_type_check;
ALTER TABLE finops.journal_entry ADD CONSTRAINT journal_entry_source_type_check CHECK (
  source_type IN ('SIMULATED_FUNDING', 'INTERNAL_TRANSFER', 'TRANSFER_REVERSAL', 'PAYMENT_SETTLEMENT', 'PAYMENT_REVERSAL')
);

CREATE TABLE finops.payment_application (
  payment_id uuid PRIMARY KEY REFERENCES finops.payment(id),
  provider_request_id uuid NOT NULL,
  provider_revision bigint NOT NULL CHECK (provider_revision > 0),
  outcome text NOT NULL CHECK (outcome IN ('SUCCEEDED', 'REJECTED')),
  journal_id uuid UNIQUE REFERENCES finops.journal_entry(id) DEFERRABLE INITIALLY DEFERRED,
  CHECK ((outcome = 'SUCCEEDED') = (journal_id IS NOT NULL))
);

CREATE TABLE finops.payment_reversal_confirmation (
  reversal_id uuid PRIMARY KEY,
  payment_id uuid NOT NULL UNIQUE REFERENCES finops.payment(id),
  simulator_instance_id uuid NOT NULL,
  provider_request_id uuid NOT NULL,
  amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  currency varchar(3) NOT NULL CHECK (currency = 'EUR'),
  UNIQUE (payment_id, reversal_id)
);

CREATE TABLE finops.payment_reversal (
  payment_id uuid PRIMARY KEY,
  reversal_id uuid NOT NULL UNIQUE,
  journal_id uuid NOT NULL UNIQUE REFERENCES finops.journal_entry(id) DEFERRABLE INITIALLY DEFERRED,
  FOREIGN KEY (payment_id, reversal_id) REFERENCES finops.payment_reversal_confirmation(payment_id, reversal_id)
);

CREATE FUNCTION finops.validate_payment_financial_effect(target uuid) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  intent finops.payment%ROWTYPE;
  held finops.ledger_hold%ROWTYPE;
  application finops.payment_application%ROWTYPE;
  confirmation finops.payment_reversal_confirmation%ROWTYPE;
  reversal finops.payment_reversal%ROWTYPE;
BEGIN
  SELECT * INTO STRICT intent FROM finops.payment WHERE id = target;
  SELECT * INTO held FROM finops.ledger_hold WHERE payment_id = target;
  SELECT * INTO application FROM finops.payment_application WHERE payment_id = target;
  SELECT * INTO confirmation FROM finops.payment_reversal_confirmation WHERE payment_id = target;
  SELECT * INTO reversal FROM finops.payment_reversal WHERE payment_id = target;

  IF (application.payment_id IS NOT NULL) <> (intent.lifecycle IN ('SETTLED', 'REJECTED', 'REVERSED'))
    OR (reversal.payment_id IS NOT NULL) <> (intent.lifecycle = 'REVERSED') THEN
    RAISE EXCEPTION 'Payment lifecycle requires its corresponding financial record' USING ERRCODE = '23514';
  END IF;

  IF application.payment_id IS NOT NULL AND (
    application.provider_request_id IS DISTINCT FROM intent.provider_request_id
    OR application.provider_revision IS DISTINCT FROM intent.provider_revision
    OR application.outcome IS DISTINCT FROM intent.provider_outcome
    OR (application.outcome = 'REJECTED') <> (intent.lifecycle = 'REJECTED')
  ) THEN
    RAISE EXCEPTION 'Payment application requires matching terminal evidence' USING ERRCODE = '23514';
  END IF;

  IF application.outcome = 'SUCCEEDED' AND (
    held.consumption_journal_id IS DISTINCT FROM application.journal_id OR NOT EXISTS (
      SELECT 1 FROM finops.journal_entry j
      JOIN finops.ledger_posting line ON line.journal_entry_id = j.id
      JOIN finops.ledger_account a ON a.id = line.ledger_account_id
      WHERE j.id = application.journal_id AND j.sealed AND j.source_type = 'PAYMENT_SETTLEMENT'
        AND j.business_reference = target AND j.currency = intent.currency
      GROUP BY j.id
      HAVING count(*) = 2 AND bool_and(line.amount_minor = intent.amount_minor)
        AND count(*) FILTER (WHERE line.direction = 'DEBIT' AND a.id = held.ledger_account_id) = 1
        AND count(*) FILTER (WHERE line.direction = 'CREDIT' AND a.purpose = 'SIMULATED_CASH'
          AND a.currency = 'EUR') = 1
    )
  ) THEN
    RAISE EXCEPTION 'Settlement requires the exact sealed liability and cash postings' USING ERRCODE = '23514';
  END IF;

  IF confirmation.payment_id IS NOT NULL AND (
    intent.lifecycle NOT IN ('SETTLED', 'REVERSED')
    OR confirmation.simulator_instance_id IS DISTINCT FROM intent.simulator_instance_id
    OR confirmation.provider_request_id <> intent.provider_request_id
    OR confirmation.amount_minor <> intent.amount_minor OR confirmation.currency <> intent.currency
  ) THEN
    RAISE EXCEPTION 'Reversal confirmation must match a settled payment' USING ERRCODE = '23514';
  END IF;

  IF reversal.payment_id IS NOT NULL AND NOT EXISTS (
    SELECT 1 FROM finops.journal_entry j
    WHERE j.id = reversal.journal_id AND j.sealed AND j.source_type = 'PAYMENT_REVERSAL'
      AND j.business_reference = confirmation.reversal_id AND j.currency = intent.currency
      AND NOT EXISTS (
        SELECT 1
        FROM (SELECT * FROM finops.ledger_posting WHERE journal_entry_id = application.journal_id) original
        FULL JOIN (SELECT * FROM finops.ledger_posting WHERE journal_entry_id = j.id) inverse USING (line_number)
        WHERE original.line_number IS NULL OR inverse.line_number IS NULL
          OR original.ledger_account_id <> inverse.ledger_account_id OR original.currency <> inverse.currency
          OR original.amount_minor <> inverse.amount_minor OR original.direction = inverse.direction
      )
  ) THEN
    RAISE EXCEPTION 'Payment reversal requires the exact inverse of the sealed settlement' USING ERRCODE = '23514';
  END IF;
END;
$$;

CREATE FUNCTION finops.verify_payment_effect_record() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  PERFORM finops.validate_payment_financial_effect(NEW.payment_id);
  RETURN NULL;
END;
$$;

CREATE FUNCTION finops.verify_payment_effect_journal() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  target uuid;
BEGIN
  IF NEW.source_type = 'PAYMENT_SETTLEMENT' THEN
    SELECT payment_id INTO target FROM finops.payment_application WHERE journal_id = NEW.id;
  ELSE
    SELECT payment_id INTO target FROM finops.payment_reversal WHERE journal_id = NEW.id;
  END IF;
  IF target IS NULL THEN
    RAISE EXCEPTION 'Payment journal requires its matching financial record' USING ERRCODE = '23514';
  END IF;
  PERFORM finops.validate_payment_financial_effect(target);
  RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER application_matches_payment AFTER INSERT ON finops.payment_application
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION finops.verify_payment_effect_record();
CREATE CONSTRAINT TRIGGER confirmation_matches_payment AFTER INSERT ON finops.payment_reversal_confirmation
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION finops.verify_payment_effect_record();
CREATE CONSTRAINT TRIGGER reversal_matches_payment AFTER INSERT ON finops.payment_reversal
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION finops.verify_payment_effect_record();
CREATE CONSTRAINT TRIGGER payment_journal_requires_effect AFTER INSERT ON finops.journal_entry
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.source_type IN ('PAYMENT_SETTLEMENT', 'PAYMENT_REVERSAL'))
  EXECUTE FUNCTION finops.verify_payment_effect_journal();

DO $$
DECLARE
  table_name text;
BEGIN
  FOREACH table_name IN ARRAY ARRAY['payment_application', 'payment_reversal_confirmation', 'payment_reversal']
  LOOP
    EXECUTE format('CREATE TRIGGER financial_record_no_rewrite BEFORE UPDATE OR DELETE ON finops.%I
      FOR EACH ROW EXECUTE FUNCTION finops.reject_ledger_mutation()', table_name);
    EXECUTE format('CREATE TRIGGER financial_record_no_truncate BEFORE TRUNCATE ON finops.%I
      FOR EACH STATEMENT EXECUTE FUNCTION finops.reject_ledger_mutation()', table_name);
  END LOOP;
END;
$$;

CREATE FUNCTION finops.lock_payment_effect_balances(target uuid, include_cash boolean) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  IF current_setting('transaction_isolation') <> 'read committed' THEN
    RAISE EXCEPTION 'Payment application requires Read Committed' USING ERRCODE = '25001';
  END IF;
  PERFORM 1 FROM finops.account a JOIN finops.payment p ON p.source_account_id = a.id
    WHERE p.id = target FOR UPDATE OF a;
  PERFORM 1 FROM finops.ledger_account_balance b
    JOIN finops.ledger_account a ON a.id = b.ledger_account_id
    JOIN finops.payment p ON p.id = target
    WHERE a.customer_account_id = p.source_account_id
      OR (include_cash AND a.purpose = 'SIMULATED_CASH' AND a.currency = p.currency)
    ORDER BY b.ledger_account_id FOR UPDATE OF b;
END;
$$;

CREATE FUNCTION finops.apply_payment_outcome(
  target uuid, request uuid, revision bigint, expected_version bigint
) RETURNS TABLE(result text, journal_id uuid)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  intent finops.payment%ROWTYPE;
  held finops.ledger_hold%ROWTYPE;
  existing finops.payment_application%ROWTYPE;
  cash uuid;
  entry uuid;
  recorded timestamptz;
BEGIN
  PERFORM finops.lock_payment_effect_balances(target, NOT EXISTS (
    SELECT 1 FROM finops.payment WHERE id = target AND provider_outcome = 'REJECTED'
  ));
  SELECT * INTO intent FROM finops.payment WHERE id = target FOR NO KEY UPDATE;
  IF NOT FOUND THEN
    RETURN QUERY SELECT 'NOT_FOUND'::text, NULL::uuid;
    RETURN;
  END IF;
  SELECT * INTO existing FROM finops.payment_application WHERE payment_id = target;
  IF FOUND AND existing.provider_request_id = request AND existing.provider_revision = revision THEN
    RETURN QUERY SELECT existing.outcome, existing.journal_id;
    RETURN;
  END IF;
  IF intent.provider_request_id IS DISTINCT FROM request OR intent.provider_revision IS DISTINCT FROM revision THEN
    RETURN QUERY SELECT 'EVIDENCE_MISMATCH'::text, NULL::uuid;
    RETURN;
  END IF;
  IF intent.lifecycle <> 'SUBMISSION_STARTED' OR intent.provider_outcome IS NULL
    OR intent.provider_outcome NOT IN ('SUCCEEDED', 'REJECTED') THEN
    RETURN QUERY SELECT 'INELIGIBLE'::text, NULL::uuid;
    RETURN;
  END IF;
  IF intent.version IS DISTINCT FROM expected_version THEN
    RETURN QUERY SELECT 'STALE_VERSION'::text, NULL::uuid;
    RETURN;
  END IF;
  SELECT * INTO held FROM finops.ledger_hold WHERE payment_id = target AND status = 'ACTIVE';
  IF NOT FOUND OR held.amount_minor <> intent.amount_minor OR held.currency <> intent.currency THEN
    RETURN QUERY SELECT 'INELIGIBLE'::text, NULL::uuid;
    RETURN;
  END IF;

  recorded := greatest(intent.updated_at, clock_timestamp());
  IF intent.provider_outcome = 'SUCCEEDED' THEN
    SELECT id INTO STRICT cash FROM finops.ledger_account WHERE purpose = 'SIMULATED_CASH' AND currency = intent.currency;
    entry := gen_random_uuid();
    INSERT INTO finops.journal_entry VALUES (entry, 'PAYMENT_SETTLEMENT', target, intent.currency, recorded, recorded, false);
    UPDATE finops.ledger_hold SET status = 'CONSUMED', consumption_journal_id = entry,
      updated_at = greatest(updated_at, recorded) WHERE payment_id = target;
    INSERT INTO finops.ledger_posting VALUES
      (entry, 1, held.ledger_account_id, intent.currency, 'DEBIT', intent.amount_minor),
      (entry, 2, cash, intent.currency, 'CREDIT', intent.amount_minor);
    UPDATE finops.journal_entry SET sealed = true WHERE id = entry;
  ELSE
    UPDATE finops.ledger_hold SET status = 'RELEASED', updated_at = greatest(updated_at, recorded)
      WHERE payment_id = target;
  END IF;
  INSERT INTO finops.payment_application VALUES (target, request, revision, intent.provider_outcome, entry);
  UPDATE finops.payment SET lifecycle = CASE intent.provider_outcome WHEN 'SUCCEEDED' THEN 'SETTLED' ELSE 'REJECTED' END,
    version = version + 1, updated_at = recorded WHERE id = target;
  RETURN QUERY SELECT intent.provider_outcome, entry;
END;
$$;

CREATE FUNCTION finops.record_payment_reversal_confirmation(
  target uuid, reversal uuid, instance uuid, request uuid, amount bigint, code text
) RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  intent finops.payment%ROWTYPE;
  saved finops.payment_reversal_confirmation%ROWTYPE;
BEGIN
  SELECT * INTO intent FROM finops.payment WHERE id = target FOR NO KEY UPDATE;
  IF NOT FOUND OR intent.lifecycle NOT IN ('SETTLED', 'REVERSED') THEN
    RETURN 'INELIGIBLE';
  END IF;
  IF reversal IS NULL OR intent.simulator_instance_id IS DISTINCT FROM instance
    OR intent.provider_request_id IS DISTINCT FROM request OR intent.amount_minor IS DISTINCT FROM amount
    OR intent.currency IS DISTINCT FROM code THEN
    RETURN 'CONFLICT';
  END IF;
  SELECT * INTO saved FROM finops.payment_reversal_confirmation WHERE payment_id = target;
  IF FOUND THEN
    RETURN CASE WHEN saved.reversal_id = reversal THEN 'ALREADY_RECORDED' ELSE 'CONFLICT' END;
  END IF;
  INSERT INTO finops.payment_reversal_confirmation VALUES (reversal, target, instance, request, amount, code)
    ON CONFLICT DO NOTHING;
  RETURN CASE WHEN FOUND THEN 'RECORDED' ELSE 'CONFLICT' END;
END;
$$;

CREATE FUNCTION finops.apply_payment_reversal(target uuid, reversal uuid, expected_version bigint)
RETURNS TABLE(result text, journal_id uuid)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  intent finops.payment%ROWTYPE;
  confirmation finops.payment_reversal_confirmation%ROWTYPE;
  application finops.payment_application%ROWTYPE;
  existing finops.payment_reversal%ROWTYPE;
  entry uuid;
  recorded timestamptz;
BEGIN
  PERFORM finops.lock_payment_effect_balances(target, true);
  SELECT * INTO intent FROM finops.payment WHERE id = target FOR NO KEY UPDATE;
  IF NOT FOUND THEN
    RETURN QUERY SELECT 'NOT_FOUND'::text, NULL::uuid;
    RETURN;
  END IF;
  SELECT * INTO existing FROM finops.payment_reversal WHERE payment_id = target;
  IF FOUND AND existing.reversal_id = reversal THEN
    RETURN QUERY SELECT 'REVERSED'::text, existing.journal_id;
    RETURN;
  END IF;
  SELECT * INTO confirmation FROM finops.payment_reversal_confirmation WHERE payment_id = target;
  IF NOT FOUND OR confirmation.reversal_id IS DISTINCT FROM reversal THEN
    RETURN QUERY SELECT 'EVIDENCE_MISMATCH'::text, NULL::uuid;
    RETURN;
  END IF;
  IF intent.lifecycle <> 'SETTLED' THEN
    RETURN QUERY SELECT 'INELIGIBLE'::text, NULL::uuid;
    RETURN;
  END IF;
  IF intent.version IS DISTINCT FROM expected_version THEN
    RETURN QUERY SELECT 'STALE_VERSION'::text, NULL::uuid;
    RETURN;
  END IF;
  SELECT * INTO STRICT application FROM finops.payment_application WHERE payment_id = target;
  recorded := greatest(intent.updated_at, clock_timestamp());
  entry := gen_random_uuid();
  INSERT INTO finops.journal_entry VALUES (entry, 'PAYMENT_REVERSAL', reversal, intent.currency, recorded, recorded, false);
  INSERT INTO finops.ledger_posting
    SELECT entry, line_number, ledger_account_id, currency,
      CASE direction WHEN 'DEBIT' THEN 'CREDIT' ELSE 'DEBIT' END, amount_minor
    FROM finops.ledger_posting WHERE journal_entry_id = application.journal_id ORDER BY line_number;
  UPDATE finops.journal_entry SET sealed = true WHERE id = entry;
  INSERT INTO finops.payment_reversal VALUES (target, reversal, entry);
  UPDATE finops.payment SET lifecycle = 'REVERSED', version = version + 1, updated_at = recorded WHERE id = target;
  RETURN QUERY SELECT 'REVERSED'::text, entry;
END;
$$;

REVOKE ALL ON FUNCTION finops.validate_payment_financial_effect(uuid), finops.verify_payment_effect_record(),
  finops.verify_payment_effect_journal(), finops.lock_payment_effect_balances(uuid, boolean),
  finops.apply_payment_outcome(uuid, uuid, bigint, bigint), finops.apply_payment_reversal(uuid, uuid, bigint),
  finops.record_payment_reversal_confirmation(uuid, uuid, uuid, uuid, bigint, text) FROM PUBLIC;

CREATE OR REPLACE FUNCTION finops.verify_payment_hold_pair() RETURNS trigger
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
    WHEN 'REVERSED' THEN 'CONSUMED'
    WHEN 'REJECTED' THEN 'RELEASED'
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
  PERFORM finops.validate_payment_financial_effect(target_id);
  RETURN NULL;
END;
$$;
