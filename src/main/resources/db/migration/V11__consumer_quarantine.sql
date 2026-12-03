CREATE TABLE finops_delivery.quarantine (
  quarantine_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  consumer_name text NOT NULL,
  cluster_id text NOT NULL,
  topic_id text NOT NULL,
  topic_name text NOT NULL,
  partition_id integer NOT NULL CHECK (partition_id >= 0),
  source_offset bigint NOT NULL CHECK (source_offset >= 0),
  original_key bytea,
  original_value bytea,
  failure_code text NOT NULL CHECK (failure_code IN ('INVALID_RECORD', 'EVENT_ID_CONFLICT', 'TRANSFER_ID_CONFLICT')),
  quarantined_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  resolved_at timestamptz,
  UNIQUE (consumer_name, cluster_id, topic_id, partition_id, source_offset)
);

CREATE VIEW finops_delivery.quarantine_status AS
  SELECT quarantine_id, consumer_name, cluster_id, topic_id, topic_name, partition_id, source_offset,
    failure_code, quarantined_at, resolved_at FROM finops_delivery.quarantine;

CREATE FUNCTION finops_delivery.check_quarantine(
  consumer text, cluster text, topic text, part integer, record_offset bigint, key_bytes bytea, value_bytes bytea
) RETURNS text LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
  SELECT coalesce((SELECT CASE WHEN q.original_key IS NOT DISTINCT FROM key_bytes
    AND q.original_value IS NOT DISTINCT FROM value_bytes THEN 'MATCH' ELSE 'MISMATCH' END
    FROM finops_delivery.quarantine q WHERE q.consumer_name = consumer AND q.cluster_id = cluster
      AND q.topic_id = topic AND q.partition_id = part AND q.source_offset = record_offset), 'ABSENT')
$$;

CREATE FUNCTION finops_delivery.quarantine_record(
  consumer text, cluster text, topic text, display_topic text, part integer, record_offset bigint,
  key_bytes bytea, value_bytes bytea, failure text
) RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
  INSERT INTO finops_delivery.quarantine (
    consumer_name, cluster_id, topic_id, topic_name, partition_id, source_offset, original_key, original_value, failure_code
  ) VALUES (consumer, cluster, topic, display_topic, part, record_offset, key_bytes, value_bytes, failure)
  ON CONFLICT (consumer_name, cluster_id, topic_id, partition_id, source_offset) DO NOTHING;
  RETURN finops_delivery.check_quarantine(consumer, cluster, topic, part, record_offset, key_bytes, value_bytes);
END;
$$;

REVOKE ALL ON FUNCTION finops_delivery.check_quarantine(text, text, text, integer, bigint, bytea, bytea),
  finops_delivery.quarantine_record(text, text, text, text, integer, bigint, bytea, bytea, text) FROM PUBLIC;
