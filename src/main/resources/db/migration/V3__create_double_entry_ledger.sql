ALTER TABLE finops.account
  ADD CONSTRAINT account_id_currency_unique UNIQUE (id, currency);

CREATE TABLE finops.ledger_account (
  id uuid PRIMARY KEY,
  code text NOT NULL UNIQUE,
  classification text NOT NULL,
  purpose text NOT NULL,
  currency varchar(3) NOT NULL CHECK (currency IN ('EUR', 'JPY', 'KWD')),
  customer_account_id uuid UNIQUE,
  created_at timestamptz NOT NULL,
  CONSTRAINT ledger_account_id_currency_unique UNIQUE (id, currency),
  CONSTRAINT ledger_account_customer_currency_fk
    FOREIGN KEY (customer_account_id, currency) REFERENCES finops.account (id, currency),
  CONSTRAINT ledger_account_purpose_check CHECK (
    (purpose = 'SIMULATED_CASH' AND classification = 'ASSET' AND customer_account_id IS NULL
      AND code = 'SIM_CASH_' || currency)
    OR
    (purpose = 'CUSTOMER_DEPOSIT' AND classification = 'LIABILITY' AND customer_account_id IS NOT NULL
      AND code = 'CUSTOMER_DEPOSIT_' || customer_account_id::text)
  )
);

CREATE UNIQUE INDEX ledger_system_purpose_currency_unique
  ON finops.ledger_account (purpose, currency) WHERE customer_account_id IS NULL;

INSERT INTO finops.ledger_account (id, code, classification, purpose, currency, created_at)
VALUES ('00000000-0000-4000-8000-000000000001', 'SIM_CASH_EUR', 'ASSET', 'SIMULATED_CASH', 'EUR', CURRENT_TIMESTAMP);

CREATE TABLE finops.journal_entry (
  id uuid PRIMARY KEY,
  source_type text NOT NULL CHECK (source_type = 'SIMULATED_FUNDING'),
  business_reference uuid NOT NULL,
  currency varchar(3) NOT NULL CHECK (currency IN ('EUR', 'JPY', 'KWD')),
  effective_at timestamptz NOT NULL,
  recorded_at timestamptz NOT NULL,
  sealed boolean NOT NULL DEFAULT false,
  CONSTRAINT journal_source_reference_unique UNIQUE (source_type, business_reference),
  CONSTRAINT journal_id_currency_unique UNIQUE (id, currency)
);

CREATE TABLE finops.ledger_posting (
  journal_entry_id uuid NOT NULL,
  line_number integer NOT NULL CHECK (line_number > 0),
  ledger_account_id uuid NOT NULL,
  currency varchar(3) NOT NULL,
  direction text NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
  amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  PRIMARY KEY (journal_entry_id, line_number),
  CONSTRAINT ledger_posting_journal_currency_fk
    FOREIGN KEY (journal_entry_id, currency) REFERENCES finops.journal_entry (id, currency),
  CONSTRAINT ledger_posting_account_currency_fk
    FOREIGN KEY (ledger_account_id, currency) REFERENCES finops.ledger_account (id, currency)
);

CREATE INDEX ledger_posting_history_idx ON finops.ledger_posting (ledger_account_id, journal_entry_id, line_number);

CREATE FUNCTION finops.reject_ledger_mutation() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
  RAISE EXCEPTION 'Ledger history is append-only' USING ERRCODE = '23514';
END;
$$;

CREATE FUNCTION finops.guard_journal() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  debits numeric;
  credits numeric;
  invalid_funding_leg boolean;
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
         END)
    INTO debits, credits, invalid_funding_leg
    FROM finops.ledger_posting p
    JOIN finops.ledger_account a ON a.id = p.ledger_account_id
    WHERE p.journal_entry_id = OLD.id;

  IF debits IS NULL OR credits IS NULL OR debits <> credits THEN
    RAISE EXCEPTION 'Journal has missing or unbalanced sides' USING ERRCODE = '23514';
  END IF;
  IF invalid_funding_leg THEN
    RAISE EXCEPTION 'Invalid simulated funding account direction' USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END;
$$;

CREATE FUNCTION finops.require_sealed_journal() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM finops.journal_entry WHERE id = NEW.id AND sealed) THEN
    RAISE EXCEPTION 'An unsealed journal cannot commit' USING ERRCODE = '23514';
  END IF;
  RETURN NULL;
END;
$$;

CREATE FUNCTION finops.guard_posting_insert() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  parent_sealed boolean;
BEGIN
  SELECT sealed INTO parent_sealed FROM finops.journal_entry WHERE id = NEW.journal_entry_id FOR UPDATE;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'Journal does not exist' USING ERRCODE = '23503';
  END IF;
  IF parent_sealed THEN
    RAISE EXCEPTION 'Cannot append to a sealed journal' USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END;
$$;

CREATE TRIGGER journal_guard BEFORE INSERT OR UPDATE ON finops.journal_entry
  FOR EACH ROW EXECUTE FUNCTION finops.guard_journal();
CREATE CONSTRAINT TRIGGER journal_requires_seal AFTER INSERT ON finops.journal_entry
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION finops.require_sealed_journal();
CREATE TRIGGER journal_no_delete BEFORE DELETE ON finops.journal_entry
  FOR EACH ROW EXECUTE FUNCTION finops.reject_ledger_mutation();
CREATE TRIGGER journal_no_truncate BEFORE TRUNCATE ON finops.journal_entry
  FOR EACH STATEMENT EXECUTE FUNCTION finops.reject_ledger_mutation();

CREATE TRIGGER posting_guard BEFORE INSERT ON finops.ledger_posting
  FOR EACH ROW EXECUTE FUNCTION finops.guard_posting_insert();
CREATE TRIGGER posting_no_rewrite BEFORE UPDATE OR DELETE ON finops.ledger_posting
  FOR EACH ROW EXECUTE FUNCTION finops.reject_ledger_mutation();
CREATE TRIGGER posting_no_truncate BEFORE TRUNCATE ON finops.ledger_posting
  FOR EACH STATEMENT EXECUTE FUNCTION finops.reject_ledger_mutation();

CREATE TRIGGER ledger_account_no_rewrite BEFORE UPDATE OR DELETE ON finops.ledger_account
  FOR EACH ROW EXECUTE FUNCTION finops.reject_ledger_mutation();
CREATE TRIGGER ledger_account_no_truncate BEFORE TRUNCATE ON finops.ledger_account
  FOR EACH STATEMENT EXECUTE FUNCTION finops.reject_ledger_mutation();
