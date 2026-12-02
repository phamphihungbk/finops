ALTER TABLE finops.journal_entry DROP CONSTRAINT journal_entry_source_type_check;
ALTER TABLE finops.journal_entry ADD CONSTRAINT journal_entry_source_type_check
  CHECK (source_type IN ('SIMULATED_FUNDING', 'INTERNAL_TRANSFER'));

CREATE TABLE finops.transfer (
  id uuid PRIMARY KEY,
  source_account_id uuid NOT NULL,
  destination_account_id uuid NOT NULL,
  amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  currency varchar(3) NOT NULL,
  initiated_by uuid NOT NULL,
  business_reference uuid NOT NULL,
  status text NOT NULL CHECK (status = 'COMPLETED'),
  created_at timestamptz NOT NULL,
  completed_at timestamptz NOT NULL CHECK (completed_at >= created_at),
  journal_entry_id uuid NOT NULL UNIQUE,
  CHECK (source_account_id <> destination_account_id),
  UNIQUE (initiated_by, business_reference),
  FOREIGN KEY (source_account_id, currency) REFERENCES finops.account(id, currency),
  FOREIGN KEY (destination_account_id, currency) REFERENCES finops.account(id, currency),
  FOREIGN KEY (journal_entry_id, currency) REFERENCES finops.journal_entry(id, currency)
    DEFERRABLE INITIALLY DEFERRED
);

CREATE INDEX transfer_source_history ON finops.transfer(source_account_id, completed_at DESC, id DESC);
CREATE INDEX transfer_destination_history ON finops.transfer(destination_account_id, completed_at DESC, id DESC);

CREATE OR REPLACE FUNCTION finops.guard_journal() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  debits numeric;
  credits numeric;
  invalid_funding_leg boolean;
  transfer_leg_count integer;
  transfer_account_count integer;
  invalid_transfer_leg boolean;
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.sealed THEN
      RAISE EXCEPTION 'A journal must be assembled before sealing' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
  END IF;

  IF OLD.sealed OR NOT NEW.sealed OR (to_jsonb(OLD) - 'sealed') <> (to_jsonb(NEW) - 'sealed') THEN
    RAISE EXCEPTION 'Only the initial journal seal is mutable' USING ERRCODE = '23514';
  END IF;

  SELECT sum(p.amount_minor) FILTER (WHERE p.direction = 'DEBIT'),
         sum(p.amount_minor) FILTER (WHERE p.direction = 'CREDIT'),
         bool_or(CASE p.direction
           WHEN 'DEBIT' THEN a.purpose <> 'SIMULATED_CASH'
           WHEN 'CREDIT' THEN a.purpose <> 'CUSTOMER_DEPOSIT'
         END),
         count(*), count(DISTINCT a.id), bool_or(a.purpose <> 'CUSTOMER_DEPOSIT')
    INTO debits, credits, invalid_funding_leg, transfer_leg_count, transfer_account_count, invalid_transfer_leg
    FROM finops.ledger_posting p
    JOIN finops.ledger_account a ON a.id = p.ledger_account_id
    WHERE p.journal_entry_id = OLD.id;

  IF debits IS NULL OR credits IS NULL OR debits <> credits THEN
    RAISE EXCEPTION 'Journal has missing or unbalanced sides' USING ERRCODE = '23514';
  END IF;
  IF OLD.source_type = 'SIMULATED_FUNDING' AND invalid_funding_leg THEN
    RAISE EXCEPTION 'Invalid simulated funding account direction' USING ERRCODE = '23514';
  END IF;
  IF OLD.source_type = 'INTERNAL_TRANSFER'
     AND (transfer_leg_count <> 2 OR transfer_account_count <> 2 OR invalid_transfer_leg) THEN
    RAISE EXCEPTION 'Invalid internal transfer legs' USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END;
$$;

-- Check both directions of the relationship, including ordinary SQL writes.
CREATE FUNCTION finops.check_transfer_journal_link() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  target_journal uuid;
BEGIN
  IF TG_TABLE_NAME = 'transfer' THEN
    target_journal := NEW.journal_entry_id;
  ELSE
    target_journal := NEW.id;
  END IF;

  IF NOT EXISTS (
    SELECT 1 FROM finops.transfer t
    JOIN finops.journal_entry j ON j.id = t.journal_entry_id
    JOIN finops.account owner ON owner.id = t.source_account_id AND owner.customer_id = t.initiated_by
    WHERE j.id = target_journal AND j.sealed AND j.source_type = 'INTERNAL_TRANSFER'
      AND j.business_reference = t.id AND j.currency = t.currency
      AND EXISTS (
        SELECT 1 FROM finops.ledger_posting p JOIN finops.ledger_account a ON a.id = p.ledger_account_id
        WHERE p.journal_entry_id = j.id AND p.direction = 'DEBIT' AND p.amount_minor = t.amount_minor
          AND a.customer_account_id = t.source_account_id
      )
      AND EXISTS (
        SELECT 1 FROM finops.ledger_posting p JOIN finops.ledger_account a ON a.id = p.ledger_account_id
        WHERE p.journal_entry_id = j.id AND p.direction = 'CREDIT' AND p.amount_minor = t.amount_minor
          AND a.customer_account_id = t.destination_account_id
      )
  ) THEN
    RAISE EXCEPTION 'Transfer must match its sealed journal' USING ERRCODE = '23514';
  END IF;
  RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER transfer_requires_journal AFTER INSERT ON finops.transfer
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION finops.check_transfer_journal_link();
CREATE CONSTRAINT TRIGGER transfer_journal_requires_business_record AFTER INSERT ON finops.journal_entry
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.source_type = 'INTERNAL_TRANSFER')
  EXECUTE FUNCTION finops.check_transfer_journal_link();
CREATE TRIGGER transfer_no_rewrite BEFORE UPDATE OR DELETE ON finops.transfer
  FOR EACH ROW EXECUTE FUNCTION finops.reject_ledger_mutation();
CREATE TRIGGER transfer_no_truncate BEFORE TRUNCATE ON finops.transfer
  FOR EACH STATEMENT EXECUTE FUNCTION finops.reject_ledger_mutation();

-- FOR UPDATE requires write privilege. Give runtime only this narrow row-lock capability.
CREATE FUNCTION finops.lock_transfer_balances(from_ledger uuid, to_ledger uuid)
RETURNS TABLE (ledger_account_id uuid, booked_minor bigint)
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT b.ledger_account_id, b.booked_minor
  FROM finops.ledger_account_balance b
  WHERE b.ledger_account_id IN (from_ledger, to_ledger)
  ORDER BY b.ledger_account_id FOR UPDATE
$$;
REVOKE ALL ON FUNCTION finops.lock_transfer_balances(uuid, uuid) FROM PUBLIC;
