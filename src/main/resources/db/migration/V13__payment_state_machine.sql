CREATE TABLE finops.payment (
  id uuid PRIMARY KEY,
  provider_request_id uuid NOT NULL UNIQUE,
  initiated_by uuid NOT NULL,
  source_account_id uuid NOT NULL,
  beneficiary_reference text NOT NULL CHECK (beneficiary_reference ~ '[^[:space:]]'),
  amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  currency varchar(3) NOT NULL CHECK (currency = 'EUR'),
  lifecycle text NOT NULL DEFAULT 'CREATED' CHECK (lifecycle IN ('CREATED', 'SUBMISSION_STARTED')),
  version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
  provider_outcome text CHECK (provider_outcome IN ('PENDING', 'SUCCEEDED', 'REJECTED')),
  provider_revision bigint CHECK (provider_revision > 0),
  ambiguous_attempt bigint CHECK (ambiguous_attempt > 0),
  created_at timestamptz NOT NULL,
  updated_at timestamptz NOT NULL CHECK (updated_at >= created_at),
  CONSTRAINT payment_source_currency FOREIGN KEY (source_account_id, currency) REFERENCES finops.account(id, currency),
  CONSTRAINT payment_evidence_pair CHECK ((provider_outcome IS NULL) = (provider_revision IS NULL)),
  CONSTRAINT payment_created_without_observations CHECK (
    lifecycle <> 'CREATED' OR (version = 0 AND provider_revision IS NULL AND ambiguous_attempt IS NULL)
  )
);

CREATE FUNCTION finops.create_payment_intent(
  payment_id uuid, request_id uuid, actor uuid, source_id uuid, beneficiary text, minor bigint, currency_code text
) RETURNS SETOF finops.payment
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  INSERT INTO finops.payment (
    id, provider_request_id, initiated_by, source_account_id, beneficiary_reference,
    amount_minor, currency, created_at, updated_at
  )
  SELECT payment_id, request_id, actor, a.id, beneficiary, minor, a.currency,
    statement_timestamp(), statement_timestamp()
  FROM finops.account a
  WHERE a.id = source_id AND a.customer_id = actor AND a.currency = currency_code
  RETURNING *
$$;

CREATE FUNCTION finops.record_payment_observation(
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

REVOKE ALL ON finops.payment FROM PUBLIC;
REVOKE ALL ON FUNCTION finops.create_payment_intent(uuid, uuid, uuid, uuid, text, bigint, text),
  finops.record_payment_observation(uuid, bigint, uuid, text, bigint, text, text, bigint, bigint) FROM PUBLIC;
