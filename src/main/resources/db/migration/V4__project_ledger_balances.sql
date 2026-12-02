SET LOCAL lock_timeout = '5s';
LOCK TABLE finops.journal_entry, finops.ledger_account, finops.ledger_posting IN SHARE ROW EXCLUSIVE MODE;

CREATE TABLE finops.ledger_account_balance (
  ledger_account_id uuid PRIMARY KEY REFERENCES finops.ledger_account (id),
  booked_minor bigint NOT NULL CHECK (booked_minor <> '-9223372036854775808'::bigint),
  updated_at timestamptz NOT NULL
);

-- Recompute independently of the incremental seal trigger.
CREATE VIEW finops.ledger_balance_reconstruction AS
SELECT a.id AS ledger_account_id, a.purpose,
       CASE a.classification
         WHEN 'ASSET' THEN coalesce(t.debits, 0) - coalesce(t.credits, 0)
         WHEN 'LIABILITY' THEN coalesce(t.credits, 0) - coalesce(t.debits, 0)
       END AS expected_minor
FROM finops.ledger_account a
LEFT JOIN (
  SELECT p.ledger_account_id,
         sum(p.amount_minor) FILTER (WHERE p.direction = 'DEBIT') AS debits,
         sum(p.amount_minor) FILTER (WHERE p.direction = 'CREDIT') AS credits
  FROM finops.ledger_posting p
  JOIN finops.journal_entry j ON j.id = p.journal_entry_id AND j.sealed
  GROUP BY p.ledger_account_id
) t ON t.ledger_account_id = a.id;

CREATE FUNCTION finops.checked_booked_minor(total numeric, account_purpose text) RETURNS bigint
LANGUAGE plpgsql IMMUTABLE STRICT SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  IF total < -9223372036854775807 OR total > 9223372036854775807 OR total <> trunc(total) THEN
    RAISE EXCEPTION 'Booked balance exceeds the Money range' USING ERRCODE = '22003';
  END IF;
  IF account_purpose = 'CUSTOMER_DEPOSIT' AND total < 0 THEN
    RAISE EXCEPTION 'Customer booked balance cannot be negative' USING ERRCODE = '23514';
  END IF;
  RETURN total::bigint;
END;
$$;

INSERT INTO finops.ledger_account_balance (ledger_account_id, booked_minor, updated_at)
SELECT ledger_account_id, finops.checked_booked_minor(expected_minor, purpose), statement_timestamp()
FROM finops.ledger_balance_reconstruction;

CREATE FUNCTION finops.initialize_ledger_balance() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  INSERT INTO finops.ledger_account_balance (ledger_account_id, booked_minor, updated_at)
  VALUES (NEW.id, 0, statement_timestamp());
  RETURN NULL;
END;
$$;

CREATE FUNCTION finops.apply_journal_balance_deltas() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
  movement record;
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
    PERFORM 1
    FROM finops.ledger_account_balance WHERE ledger_account_id = movement.ledger_account_id
    FOR UPDATE;
    IF NOT FOUND THEN
      RAISE EXCEPTION 'Ledger account balance projection is missing' USING ERRCODE = '23514';
    END IF;
    IF movement.delta <> 0 THEN
      UPDATE finops.ledger_account_balance
      SET booked_minor = finops.checked_booked_minor(booked_minor::numeric + movement.delta, movement.purpose),
          updated_at = clock_timestamp()
      WHERE ledger_account_id = movement.ledger_account_id;
    END IF;
  END LOOP;
  RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION finops.checked_booked_minor(numeric, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION finops.initialize_ledger_balance() FROM PUBLIC;
REVOKE ALL ON FUNCTION finops.apply_journal_balance_deltas() FROM PUBLIC;

CREATE TRIGGER ledger_balance_initialize AFTER INSERT ON finops.ledger_account
  FOR EACH ROW EXECUTE FUNCTION finops.initialize_ledger_balance();

CREATE TRIGGER journal_apply_balance AFTER UPDATE OF sealed ON finops.journal_entry
  FOR EACH ROW WHEN (NOT OLD.sealed AND NEW.sealed)
  EXECUTE FUNCTION finops.apply_journal_balance_deltas();
