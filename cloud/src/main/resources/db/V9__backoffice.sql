-- Back-office money work (dues receipts, wallet top-ups, expenses, stock entries) can be done by a staff member on a
-- device OR by the owner / manager / accountant on the website. Each row records exactly who: a staff id, a website
-- account, or both (an owner signed in to a counter with their PIN has both).

ALTER TABLE wallet_txns
    ALTER COLUMN created_by DROP NOT NULL,
    ADD COLUMN created_by_account uuid REFERENCES accounts(id),
    ADD COLUMN request_id text CHECK (request_id ~ '^[A-Za-z0-9_-]{8,80}$'),
    ADD CONSTRAINT wallet_txns_who CHECK (created_by IS NOT NULL OR created_by_account IS NOT NULL);
-- a double-tapped top-up is booked once (only the TOPUP row carries the request id; its BONUS row does not)
CREATE UNIQUE INDEX wallet_txns_request ON wallet_txns (outlet_id, request_id) WHERE request_id IS NOT NULL;

ALTER TABLE expense_vouchers
    ALTER COLUMN created_by DROP NOT NULL,
    ADD COLUMN created_by_account uuid REFERENCES accounts(id),
    ADD COLUMN request_id text CHECK (request_id ~ '^[A-Za-z0-9_-]{8,80}$'),
    ADD CONSTRAINT expense_vouchers_who CHECK (created_by IS NOT NULL OR created_by_account IS NOT NULL);
CREATE UNIQUE INDEX expense_vouchers_request ON expense_vouchers (outlet_id, request_id) WHERE request_id IS NOT NULL;

ALTER TABLE stock_txns
    ALTER COLUMN created_by DROP NOT NULL,
    ADD COLUMN created_by_account uuid REFERENCES accounts(id),
    ADD CONSTRAINT stock_txns_who CHECK (created_by IS NOT NULL OR created_by_account IS NOT NULL OR type IN ('SALE', 'SALE_REVERSAL'));

-- Money a credit customer paid against their dues. Numbered per outlet with no gaps, printed as a receipt.
CREATE TABLE customer_receipts (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id          uuid NOT NULL REFERENCES outlets(id),
    receipt_no         bigint NOT NULL,
    customer_id        uuid NOT NULL REFERENCES customers(id),
    amount             bigint NOT NULL CHECK (amount > 0),
    mode               text NOT NULL CHECK (mode IN ('CASH', 'CARD', 'UPI')),
    reference          text NOT NULL DEFAULT '',
    note               text NOT NULL DEFAULT '',
    due_after          bigint NOT NULL,
    request_id         text CHECK (request_id ~ '^[A-Za-z0-9_-]{8,80}$'),
    work_period_id     uuid REFERENCES work_periods(id),
    created_by         uuid REFERENCES staff(id),
    created_by_account uuid REFERENCES accounts(id),
    created_at         timestamptz NOT NULL DEFAULT now(),
    UNIQUE (outlet_id, receipt_no),
    CHECK (created_by IS NOT NULL OR created_by_account IS NOT NULL)
);
CREATE UNIQUE INDEX customer_receipts_request ON customer_receipts (outlet_id, request_id) WHERE request_id IS NOT NULL;
CREATE INDEX customer_receipts_customer ON customer_receipts (outlet_id, customer_id, created_at);
CREATE INDEX customer_receipts_time ON customer_receipts (outlet_id, created_at);

ALTER TABLE customer_receipts ENABLE ROW LEVEL SECURITY;
ALTER TABLE customer_receipts FORCE ROW LEVEL SECURITY;
CREATE POLICY customer_receipts_all ON customer_receipts USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));

-- customer search by name or phone digits
CREATE INDEX customers_name ON customers (business_id, lower(name));
