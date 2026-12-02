ALTER TABLE finops.journal_entry DROP CONSTRAINT journal_entry_source_type_check;
ALTER TABLE finops.journal_entry ADD CONSTRAINT journal_entry_source_type_check
  CHECK (source_type IN ('SIMULATED_FUNDING', 'INTERNAL_TRANSFER', 'TRANSFER_REVERSAL'));

CREATE TABLE finops.transfer_reversal (
  id uuid PRIMARY KEY,
  original_transfer_id uuid NOT NULL UNIQUE REFERENCES finops.transfer(id),
  journal_entry_id uuid NOT NULL UNIQUE REFERENCES finops.journal_entry(id) DEFERRABLE INITIALLY DEFERRED,
  reversed_at timestamptz NOT NULL,
  admin_issuer text NOT NULL CHECK (admin_issuer <> ''),
  admin_subject text NOT NULL CHECK (admin_subject <> ''),
  reason text NOT NULL CHECK (char_length(reason) BETWEEN 1 AND 250 AND reason = btrim(reason)),
  idempotency_key uuid NOT NULL,
  fingerprint_version smallint NOT NULL CHECK (fingerprint_version > 0),
  request_fingerprint varchar(64) NOT NULL CHECK (request_fingerprint ~ '^[0-9a-f]{64}$'),
  UNIQUE (admin_issuer, admin_subject, idempotency_key)
);

CREATE FUNCTION finops.check_transfer_reversal_journal() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  target_journal uuid;
BEGIN
  IF TG_TABLE_NAME = 'transfer_reversal' THEN
    target_journal := NEW.journal_entry_id;
  ELSE
    target_journal := NEW.id;
  END IF;

  IF NOT EXISTS (
    SELECT 1
    FROM finops.transfer_reversal r
    JOIN finops.transfer t ON t.id = r.original_transfer_id
    JOIN finops.journal_entry j ON j.id = r.journal_entry_id
    WHERE j.id = target_journal AND j.sealed AND j.source_type = 'TRANSFER_REVERSAL'
      AND j.business_reference = r.id AND j.currency = t.currency
      AND j.effective_at = r.reversed_at AND j.recorded_at = r.reversed_at
      AND NOT EXISTS (
        SELECT 1
        FROM (SELECT * FROM finops.ledger_posting WHERE journal_entry_id = t.journal_entry_id) original
        FULL JOIN (SELECT * FROM finops.ledger_posting WHERE journal_entry_id = j.id) inverse USING (line_number)
        WHERE original.line_number IS NULL OR inverse.line_number IS NULL
          OR original.ledger_account_id <> inverse.ledger_account_id
          OR original.currency <> inverse.currency
          OR original.amount_minor <> inverse.amount_minor
          OR original.direction = inverse.direction
      )
  ) THEN
    RAISE EXCEPTION 'Reversal must match the exact inverse of the original journal' USING ERRCODE = '23514';
  END IF;
  RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER reversal_requires_journal AFTER INSERT ON finops.transfer_reversal
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION finops.check_transfer_reversal_journal();
CREATE CONSTRAINT TRIGGER reversal_journal_requires_business_record AFTER INSERT ON finops.journal_entry
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.source_type = 'TRANSFER_REVERSAL')
  EXECUTE FUNCTION finops.check_transfer_reversal_journal();
CREATE TRIGGER reversal_no_rewrite BEFORE UPDATE OR DELETE ON finops.transfer_reversal
  FOR EACH ROW EXECUTE FUNCTION finops.reject_ledger_mutation();
CREATE TRIGGER reversal_no_truncate BEFORE TRUNCATE ON finops.transfer_reversal
  FOR EACH STATEMENT EXECUTE FUNCTION finops.reject_ledger_mutation();
