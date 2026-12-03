-- Run after V9 as the migration owner. Pass a dedicated non-owning role with no inherited grants.
\set ON_ERROR_STOP on
BEGIN;
GRANT USAGE ON SCHEMA finops_delivery TO :"runtime_role";
GRANT SELECT, INSERT ON finops_delivery.consumer_receipt, finops_delivery.transfer_completion TO :"runtime_role";
COMMIT;
