CREATE SCHEMA finops_delivery;

CREATE TABLE finops_delivery.consumer_receipt (
  consumer_name text NOT NULL,
  event_id uuid NOT NULL,
  PRIMARY KEY (consumer_name, event_id)
);

CREATE TABLE finops_delivery.transfer_completion (
  transfer_id uuid PRIMARY KEY,
  event_id uuid NOT NULL UNIQUE,
  occurred_at timestamptz NOT NULL
);
