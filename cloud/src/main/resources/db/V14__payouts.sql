-- Phase 6: Zomato / Swiggy settlement (payouts level 1) moves from the tablet to the cloud.
-- Per outlet and platform: when the platform pays (the cycle), what it deducts (rate cards, dated), and what arrived
-- in the bank (recorded payouts, each with a balanced journal). The payout check (level 2) reads the same tables.

CREATE TABLE settlement_cycles (
    outlet_id         uuid NOT NULL REFERENCES outlets(id),
    platform          text NOT NULL CHECK (platform IN ('ZOMATO', 'SWIGGY')),
    cycle_type        text NOT NULL DEFAULT 'WEEKLY' CHECK (cycle_type IN ('WEEKLY', 'DAILY', 'EVERY_N_DAYS')),
    window_start_day  int  NOT NULL DEFAULT 1 CHECK (window_start_day BETWEEN 1 AND 7),
    payout_day        int  NOT NULL DEFAULT 4 CHECK (payout_day BETWEEN 0 AND 60),
    every_n_days      int  NOT NULL DEFAULT 7 CHECK (every_n_days BETWEEN 1 AND 31),
    anchor            date NOT NULL DEFAULT CURRENT_DATE,
    skip_sunday       boolean NOT NULL DEFAULT true,
    updated_at        timestamptz NOT NULL DEFAULT now(),
    updated_by        uuid REFERENCES accounts(id),
    PRIMARY KEY (outlet_id, platform)
);

-- The platform's terms from a date on. The card in force on an order's date is used for it.
CREATE TABLE rate_cards (
    id                      uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id               uuid NOT NULL REFERENCES outlets(id),
    platform                text NOT NULL CHECK (platform IN ('ZOMATO', 'SWIGGY')),
    effective_from          date NOT NULL,
    commission_bps          int  NOT NULL DEFAULT 0 CHECK (commission_bps BETWEEN 0 AND 6000),
    commission_base         text NOT NULL DEFAULT 'AFTER_DISCOUNT_BEFORE_TAX' CHECK (commission_base IN ('AFTER_DISCOUNT_BEFORE_TAX', 'GROSS_WITH_TAX')),
    commission_on_packaging boolean NOT NULL DEFAULT true,
    payment_fee_bps         int  NOT NULL DEFAULT 0 CHECK (payment_fee_bps BETWEEN 0 AND 1000),
    fixed_fee_per_order     bigint NOT NULL DEFAULT 0 CHECK (fixed_fee_per_order BETWEEN 0 AND 100000),
    gst_on_fees_bps         int  NOT NULL DEFAULT 1800 CHECK (gst_on_fees_bps BETWEEN 0 AND 2800),
    tds_bps                 int  NOT NULL DEFAULT 10 CHECK (tds_bps BETWEEN 0 AND 1000),
    tcs_bps                 int  NOT NULL DEFAULT 0 CHECK (tcs_bps BETWEEN 0 AND 1000),
    platform_pays_gst       boolean NOT NULL DEFAULT true,
    tolerance_per_order     bigint NOT NULL DEFAULT 100 CHECK (tolerance_per_order BETWEEN 0 AND 100000),
    tolerance_per_payout    bigint NOT NULL DEFAULT 1000 CHECK (tolerance_per_payout BETWEEN 0 AND 10000000),
    updated_at              timestamptz NOT NULL DEFAULT now(),
    updated_by              uuid REFERENCES accounts(id),
    UNIQUE (outlet_id, platform, effective_from)
);

-- A payout that arrived in the bank, with the deductions the platform's statement shows. Never deleted: a wrong one is
-- voided and its journal reversed.
CREATE TABLE payout_receipts (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id          uuid NOT NULL REFERENCES outlets(id),
    platform           text NOT NULL CHECK (platform IN ('ZOMATO', 'SWIGGY')),
    window_start       date NOT NULL,
    window_end         date NOT NULL CHECK (window_end >= window_start),
    received_on        date NOT NULL,
    received           bigint NOT NULL CHECK (received > 0),
    commission         bigint NOT NULL DEFAULT 0 CHECK (commission >= 0),
    fees               bigint NOT NULL DEFAULT 0 CHECK (fees >= 0),
    gst_on_fees        bigint NOT NULL DEFAULT 0 CHECK (gst_on_fees >= 0),
    tds                bigint NOT NULL DEFAULT 0 CHECK (tds >= 0),
    tcs                bigint NOT NULL DEFAULT 0 CHECK (tcs >= 0),
    gst_by_platform    bigint NOT NULL DEFAULT 0 CHECK (gst_by_platform >= 0),
    other              bigint NOT NULL DEFAULT 0 CHECK (other >= 0),
    utr                text NOT NULL DEFAULT '' CHECK (utr ~ '^([A-Za-z0-9/-]{6,40})?$'),
    note               text NOT NULL DEFAULT '' CHECK (length(note) <= 300),
    expected_at_record bigint NOT NULL DEFAULT 0,
    voided             boolean NOT NULL DEFAULT false,
    void_reason        text NOT NULL DEFAULT '' CHECK (length(void_reason) <= 200),
    voided_at          timestamptz,
    voided_by_account  uuid REFERENCES accounts(id),
    created_by         uuid REFERENCES staff(id),
    created_by_account uuid REFERENCES accounts(id),
    created_at         timestamptz NOT NULL DEFAULT now(),
    request_id         text,
    UNIQUE (outlet_id, request_id)
);
CREATE INDEX payout_receipts_window ON payout_receipts (outlet_id, platform, window_start);
-- the same bank transfer cannot be recorded twice for one platform
CREATE UNIQUE INDEX payout_receipts_utr ON payout_receipts (outlet_id, platform, upper(utr)) WHERE utr <> '' AND NOT voided;

-- aggregator bills by date, for cycles and the payout check
CREATE INDEX IF NOT EXISTS bills_type_time ON bills (outlet_id, order_type, created_at);

ALTER TABLE settlement_cycles ENABLE ROW LEVEL SECURITY; ALTER TABLE settlement_cycles FORCE ROW LEVEL SECURITY;
ALTER TABLE rate_cards ENABLE ROW LEVEL SECURITY;        ALTER TABLE rate_cards FORCE ROW LEVEL SECURITY;
ALTER TABLE payout_receipts ENABLE ROW LEVEL SECURITY;   ALTER TABLE payout_receipts FORCE ROW LEVEL SECURITY;
CREATE POLICY settlement_cycles_all ON settlement_cycles USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY rate_cards_all ON rate_cards USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY payout_receipts_all ON payout_receipts USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
