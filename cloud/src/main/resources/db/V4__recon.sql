-- v2.2: payout reconciliation (paid add-on). The original file is kept for disputes.

CREATE TABLE payout_files (
    id           bigserial PRIMARY KEY,
    outlet_id    uuid NOT NULL REFERENCES outlets(id),
    platform     text NOT NULL,
    file_name    text NOT NULL,
    sha256       text NOT NULL,
    content      bytea NOT NULL,
    uploaded_by  uuid REFERENCES accounts(id),
    uploaded_at  timestamptz NOT NULL DEFAULT now(),
    period_from  date,
    period_to    date,
    line_count   int NOT NULL DEFAULT 0,
    summary      jsonb NOT NULL DEFAULT '{}'::jsonb,
    UNIQUE (outlet_id, sha256)
);

CREATE TABLE payout_lines (
    id              bigserial PRIMARY KEY,
    file_id         bigint NOT NULL REFERENCES payout_files(id) ON DELETE CASCADE,
    outlet_id       uuid NOT NULL REFERENCES outlets(id),
    order_ref       text NOT NULL,
    order_date      date,
    status          text NOT NULL DEFAULT '',
    order_total     bigint NOT NULL DEFAULT 0,
    item_total      bigint NOT NULL DEFAULT 0,
    restaurant_disc bigint NOT NULL DEFAULT 0,
    packaging       bigint NOT NULL DEFAULT 0,
    commission      bigint NOT NULL DEFAULT 0,
    payment_fee     bigint NOT NULL DEFAULT 0,
    gst_on_fees     bigint NOT NULL DEFAULT 0,
    tds             bigint NOT NULL DEFAULT 0,
    tcs             bigint NOT NULL DEFAULT 0,
    gst_by_platform bigint NOT NULL DEFAULT 0,
    other           bigint NOT NULL DEFAULT 0,
    net_payout      bigint NOT NULL DEFAULT 0,
    utr             text NOT NULL DEFAULT '',
    raw             jsonb NOT NULL
);
CREATE INDEX payout_lines_file_idx ON payout_lines (file_id);

CREATE TABLE recon_issues (
    id          bigserial PRIMARY KEY,
    file_id     bigint NOT NULL REFERENCES payout_files(id) ON DELETE CASCADE,
    outlet_id   uuid NOT NULL REFERENCES outlets(id),
    category    text NOT NULL,
    order_ref   text NOT NULL DEFAULT '',
    bill_label  text NOT NULL DEFAULT '',
    expected    bigint NOT NULL DEFAULT 0,
    actual      bigint NOT NULL DEFAULT 0,
    details     text NOT NULL DEFAULT '',
    status      text NOT NULL DEFAULT 'OPEN',     -- OPEN RAISED RESOLVED
    note        text NOT NULL DEFAULT '',
    updated_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX recon_issues_file_idx ON recon_issues (file_id, category);

ALTER TABLE payout_files ENABLE ROW LEVEL SECURITY;   ALTER TABLE payout_files FORCE ROW LEVEL SECURITY;
ALTER TABLE payout_lines ENABLE ROW LEVEL SECURITY;   ALTER TABLE payout_lines FORCE ROW LEVEL SECURITY;
ALTER TABLE recon_issues ENABLE ROW LEVEL SECURITY;   ALTER TABLE recon_issues FORCE ROW LEVEL SECURITY;
CREATE POLICY payout_files_all ON payout_files USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY payout_lines_all ON payout_lines USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY recon_issues_all ON recon_issues USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
