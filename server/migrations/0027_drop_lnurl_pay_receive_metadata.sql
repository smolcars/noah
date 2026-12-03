-- LNURL-pay payer data, comments and the deliveries matched to them now live in Redis and expire
-- there (docs/lnurl_pay.md), and pushes carry them without a per-app key.
DROP TABLE lnurl_pay_receive_reported_vtxos;
DROP TABLE lnurl_pay_receive_arkoor_observations;
DROP TABLE lnurl_pay_receive_metadata;
ALTER TABLE push_tokens DROP COLUMN notification_key;
