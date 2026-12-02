ALTER TABLE finops.transfer
  ADD COLUMN idempotency_key uuid,
  ADD COLUMN fingerprint_version smallint,
  ADD COLUMN request_fingerprint varchar(64),
  ADD COLUMN replay_http_status smallint,
  ADD COLUMN replay_location text,
  ADD COLUMN replay_body jsonb,
  ADD CONSTRAINT transfer_replay_record_check CHECK (
    num_nonnulls(idempotency_key, fingerprint_version, request_fingerprint,
      replay_http_status, replay_location, replay_body) = 0
    OR (
      num_nonnulls(idempotency_key, fingerprint_version, request_fingerprint,
        replay_http_status, replay_location, replay_body) = 6
      AND fingerprint_version > 0
      AND request_fingerprint ~ '^[0-9a-f]{64}$'
      AND replay_http_status = 201
      AND replay_location = '/api/v1/transfers/' || id::text
      AND jsonb_typeof(replay_body) = 'object'
    )
  );

CREATE UNIQUE INDEX transfer_actor_idempotency_key_unique
  ON finops.transfer (initiated_by, idempotency_key)
  WHERE idempotency_key IS NOT NULL;
