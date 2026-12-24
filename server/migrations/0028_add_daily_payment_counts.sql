-- Payments seen in wallet mailboxes, per UTC day. Totals only: no wallet, amount or payment ID.
CREATE TABLE daily_payment_counts (
    day DATE NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('ark_receive', 'lightning_receive', 'lightning_send')),
    count BIGINT NOT NULL CHECK (count > 0),
    PRIMARY KEY (day, kind)
);
