ALTER TABLE finops.payment
  ADD COLUMN simulator_instance_id uuid,
  ADD COLUMN submission_fence_hash bytea,
  ADD COLUMN submission_attempt bigint NOT NULL DEFAULT 0,
  ADD CONSTRAINT payment_submission_metadata CHECK (
    (lifecycle IN ('SUBMISSION_STARTED', 'SETTLED') AND simulator_instance_id IS NOT NULL
      AND submission_fence_hash IS NOT NULL AND submission_attempt > 0)
    OR (lifecycle NOT IN ('SUBMISSION_STARTED', 'SETTLED') AND simulator_instance_id IS NULL
      AND submission_fence_hash IS NULL AND submission_attempt = 0)
  ),
  ADD CONSTRAINT payment_ambiguity_allocated CHECK (ambiguous_attempt <= submission_attempt);

CREATE FUNCTION finops.start_payment_submission(
  target_id uuid, actor uuid, expected_version bigint, instance_id uuid, fence uuid
) RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  source_id uuid;
  source_row finops.account%ROWTYPE;
  intent finops.payment%ROWTYPE;
  liability uuid;
BEGIN
  IF target_id IS NULL OR actor IS NULL OR expected_version IS NULL OR expected_version < 0
    OR instance_id IS NULL OR fence IS NULL THEN
    RETURN 'INVALID_INPUT';
  END IF;
  IF current_setting('transaction_isolation') <> 'read committed' THEN
    RAISE EXCEPTION 'Submission requires Read Committed' USING ERRCODE = '25001';
  END IF;
  SELECT source_account_id INTO source_id FROM finops.payment WHERE id = target_id AND initiated_by = actor;
  SELECT * INTO source_row FROM finops.account WHERE id = source_id AND customer_id = actor FOR UPDATE;
  IF NOT FOUND THEN
    RETURN 'SOURCE_UNAVAILABLE';
  END IF;
  SELECT id INTO liability FROM finops.ledger_account
    WHERE customer_account_id = source_id AND purpose = 'CUSTOMER_DEPOSIT';
  PERFORM 1 FROM finops.ledger_account_balance WHERE ledger_account_id = liability FOR UPDATE;
  IF NOT FOUND THEN
    liability := NULL;
  END IF;
  SELECT * INTO intent FROM finops.payment WHERE id = target_id FOR NO KEY UPDATE;
  IF NOT FOUND OR intent.initiated_by <> actor OR intent.source_account_id <> source_id THEN
    RETURN 'SOURCE_UNAVAILABLE';
  END IF;
  IF intent.lifecycle = 'SUBMISSION_STARTED' THEN
    RETURN 'ALREADY_STARTED';
  END IF;
  IF intent.lifecycle <> 'RESERVED' THEN
    RETURN 'ILLEGAL_TRANSITION';
  END IF;
  IF intent.version <> expected_version THEN
    RETURN 'STALE_VERSION';
  END IF;
  IF source_row.status <> 'ACTIVE' OR source_row.currency <> intent.currency THEN
    RETURN 'SOURCE_INELIGIBLE';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM finops.ledger_hold WHERE payment_id = target_id
    AND ledger_account_id = liability AND status = 'ACTIVE'
    AND amount_minor = intent.amount_minor AND currency = intent.currency) THEN
    RETURN 'HOLD_UNAVAILABLE';
  END IF;
  UPDATE finops.payment SET lifecycle = 'SUBMISSION_STARTED', simulator_instance_id = instance_id,
    submission_fence_hash = sha256(uuid_send(fence)), submission_attempt = 1, version = version + 1,
    updated_at = greatest(updated_at, clock_timestamp()) WHERE id = target_id;
  RETURN 'STARTED';
END;
$$;

CREATE FUNCTION finops.allocate_payment_attempt(target_id uuid, instance_id uuid, fence uuid, prior bigint)
RETURNS bigint LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  UPDATE finops.payment SET submission_attempt = submission_attempt + 1, version = version + 1,
    updated_at = greatest(updated_at, clock_timestamp())
  WHERE id = target_id AND lifecycle = 'SUBMISSION_STARTED' AND simulator_instance_id = instance_id
    AND submission_fence_hash = sha256(uuid_send(fence)) AND submission_attempt = prior
  RETURNING submission_attempt
$$;

CREATE FUNCTION finops.record_current_payment_observation(
  target_id uuid, observed_request uuid, observed_beneficiary text, observed_minor bigint,
  observed_currency text, observed_outcome text, observed_revision bigint, observed_attempt bigint
) RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  current_version bigint;
BEGIN
  SELECT version INTO current_version FROM finops.payment WHERE id = target_id FOR NO KEY UPDATE;
  IF NOT FOUND THEN
    RETURN 'NOT_FOUND';
  END IF;
  RETURN finops.record_payment_observation(target_id, current_version, observed_request, observed_beneficiary,
    observed_minor, observed_currency, observed_outcome, observed_revision, observed_attempt);
END;
$$;

REVOKE ALL ON FUNCTION finops.start_payment_submission(uuid, uuid, bigint, uuid, uuid),
  finops.allocate_payment_attempt(uuid, uuid, uuid, bigint),
  finops.record_current_payment_observation(uuid, uuid, text, bigint, text, text, bigint, bigint) FROM PUBLIC;

CREATE OR REPLACE FUNCTION finops.record_payment_observation(
  target_id uuid, expected_version bigint, observed_request uuid, observed_beneficiary text,
  observed_minor bigint, observed_currency text, observed_outcome text, observed_revision bigint,
  observed_attempt bigint
) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  current_payment finops.payment%ROWTYPE;
BEGIN
  IF expected_version IS NULL OR expected_version < 0 OR target_id IS NULL THEN
    RETURN 'INVALID_INPUT';
  END IF;

  IF observed_attempt IS NULL THEN
    IF num_nonnulls(observed_request, observed_beneficiary, observed_minor, observed_currency,
      observed_outcome, observed_revision) <> 6
      OR observed_revision <= 0 OR observed_minor <= 0 OR observed_beneficiary !~ '[^[:space:]]'
      OR observed_outcome NOT IN ('PENDING', 'SUCCEEDED', 'REJECTED') THEN
      RETURN 'INVALID_INPUT';
    END IF;
  ELSIF observed_attempt <= 0 OR num_nonnulls(observed_request, observed_beneficiary, observed_minor,
    observed_currency, observed_outcome, observed_revision) <> 0 THEN
    RETURN 'INVALID_INPUT';
  END IF;

  SELECT * INTO current_payment FROM finops.payment WHERE id = target_id FOR NO KEY UPDATE;
  IF NOT FOUND THEN
    RETURN 'NOT_FOUND';
  END IF;
  IF current_payment.lifecycle <> 'SUBMISSION_STARTED' THEN
    RETURN 'ILLEGAL_TRANSITION';
  END IF;

  IF observed_attempt > current_payment.submission_attempt THEN
    RETURN 'INVALID_INPUT';
  END IF;

  IF observed_attempt IS NULL THEN
    IF observed_request <> current_payment.provider_request_id
      OR observed_beneficiary COLLATE "C" <> current_payment.beneficiary_reference COLLATE "C"
      OR observed_minor <> current_payment.amount_minor OR observed_currency <> current_payment.currency THEN
      RETURN 'INTENT_MISMATCH';
    END IF;
    IF observed_revision = current_payment.provider_revision AND observed_outcome = current_payment.provider_outcome THEN
      RETURN 'ALREADY_RECORDED';
    END IF;
    IF current_payment.provider_outcome IN ('SUCCEEDED', 'REJECTED') THEN
      IF observed_outcome = 'PENDING' AND observed_revision < current_payment.provider_revision THEN
        RETURN 'STALE_EVIDENCE';
      END IF;
      RETURN 'EVIDENCE_CONFLICT';
    END IF;
    IF observed_revision < current_payment.provider_revision THEN
      RETURN 'STALE_EVIDENCE';
    END IF;
    IF observed_revision = current_payment.provider_revision
      OR (current_payment.provider_outcome = 'PENDING' AND observed_outcome = 'PENDING') THEN
      RETURN 'EVIDENCE_CONFLICT';
    END IF;
  ELSE
    IF observed_attempt = current_payment.ambiguous_attempt THEN
      RETURN 'ALREADY_RECORDED';
    END IF;
    IF observed_attempt < current_payment.ambiguous_attempt THEN
      RETURN 'STALE_OBSERVATION';
    END IF;
  END IF;

  IF current_payment.version <> expected_version THEN
    RETURN 'VERSION_CONFLICT';
  END IF;

  UPDATE finops.payment SET
    provider_outcome = coalesce(observed_outcome, current_payment.provider_outcome),
    provider_revision = coalesce(observed_revision, current_payment.provider_revision),
    ambiguous_attempt = coalesce(observed_attempt, current_payment.ambiguous_attempt),
    version = current_payment.version + 1,
    updated_at = greatest(clock_timestamp(), current_payment.updated_at)
  WHERE id = target_id;
  RETURN 'RECORDED';
END;
$$;
