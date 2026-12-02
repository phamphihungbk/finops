CREATE TABLE finops.account (
  id uuid PRIMARY KEY,
  customer_id uuid NOT NULL,
  currency varchar(3) NOT NULL,
  status varchar(7) NOT NULL,
  created_at timestamptz NOT NULL,
  updated_at timestamptz NOT NULL,
  CONSTRAINT account_currency_supported CHECK (currency = 'EUR'),
  CONSTRAINT account_status_supported CHECK (status IN ('PENDING', 'ACTIVE', 'BLOCKED')),
  CONSTRAINT account_timestamp_order CHECK (updated_at >= created_at)
);

CREATE INDEX account_customer_listing_idx
  ON finops.account (customer_id, created_at DESC, id DESC);
