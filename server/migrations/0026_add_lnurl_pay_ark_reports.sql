-- LNURL-pay receives over Ark that the payer reports (`reportMethod=vtxo`, docs/lnurl_pay.md#report):
-- the callback reserves an `awaiting_report` record, and the payer posts the VTXOs its payment
-- created to the record's report URL.
ALTER TABLE lnurl_pay_receive_metadata DROP CONSTRAINT lnurl_pay_receive_metadata_state_check;
ALTER TABLE lnurl_pay_receive_metadata ADD CONSTRAINT lnurl_pay_receive_metadata_state_check
    CHECK (state IN ('awaiting_invoice', 'awaiting_payment', 'awaiting_report', 'ready'));

-- Keyed hash of the report URL's token. The token itself is never stored.
ALTER TABLE lnurl_pay_receive_metadata ADD COLUMN report_token_lookup BYTEA;

CREATE UNIQUE INDEX idx_lnurl_pay_receive_metadata_report_token
    ON lnurl_pay_receive_metadata(report_token_lookup)
    WHERE report_token_lookup IS NOT NULL;

CREATE INDEX idx_lnurl_pay_receive_metadata_awaiting_report
    ON lnurl_pay_receive_metadata(recipient_pubkey, created_at)
    WHERE state = 'awaiting_report';

-- Keyed hashes of the VTXOs each report named: the first report binds them, so no other record
-- can claim the same payment.
CREATE TABLE lnurl_pay_receive_reported_vtxos (
    recipient_pubkey TEXT NOT NULL,
    vtxo_lookup BYTEA NOT NULL,
    metadata_id UUID NOT NULL REFERENCES lnurl_pay_receive_metadata(id) ON DELETE CASCADE,
    PRIMARY KEY (recipient_pubkey, vtxo_lookup)
);

CREATE INDEX idx_lnurl_pay_receive_reported_vtxos_metadata
    ON lnurl_pay_receive_reported_vtxos(metadata_id);

-- A delivery that fits a record still waiting for its report, kept after the mailbox moved on so
-- a late report can still bind it.
ALTER TABLE lnurl_pay_receive_arkoor_observations
    ADD COLUMN kept_for_report BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX idx_lnurl_pay_receive_arkoor_observations_kept_for_report
    ON lnurl_pay_receive_arkoor_observations(recipient_pubkey)
    WHERE kept_for_report AND metadata_id IS NULL;
