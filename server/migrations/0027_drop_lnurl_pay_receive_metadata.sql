-- LNURL-pay payer data, comments and the deliveries matched to them now live in Redis and expire
-- there (docs/lnurl_pay.md). `push_tokens.notification_key` is left nullable and unused here so
-- rolling deploys do not fail push registrations from the previous server; drop it in a follow-up.
DROP TABLE lnurl_pay_receive_reported_vtxos;
DROP TABLE lnurl_pay_receive_arkoor_observations;
DROP TABLE lnurl_pay_receive_metadata;
