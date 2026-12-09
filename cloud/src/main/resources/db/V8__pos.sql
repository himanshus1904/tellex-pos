-- V8: the POS itself lives in the cloud (system of record).
-- Money is integer paise; rates are basis points (500 = 5%). Every row carries business_id or outlet_id,
-- and row-level security (FORCE) limits every table to who may see that business / outlet.
-- The rules that must never break are enforced here as well as in code:
--   one running order per table, one open day per outlet, unique bill numbers per series and financial year,
--   idempotent KOT / payment requests, balanced journals, ledger rows never edited.

-- ================================================================ menu (shared by the business's outlets)

-- Kitchen sections (Main kitchen, Tandoor, Bar). Each outlet maps a section to its own printer (outlet_kitchens).
CREATE TABLE kitchens (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    business_id uuid NOT NULL REFERENCES businesses(id),
    name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 40),
    sort_order  int  NOT NULL DEFAULT 0,
    active      boolean NOT NULL DEFAULT true,
    updated_at  timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX kitchens_name ON kitchens (business_id, lower(name)) WHERE active;

CREATE TABLE menu_categories (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    business_id uuid NOT NULL REFERENCES businesses(id),
    name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 60),
    name_hi     text NOT NULL DEFAULT '',
    kitchen_id  uuid REFERENCES kitchens(id),
    sort_order  int  NOT NULL DEFAULT 0,
    active      boolean NOT NULL DEFAULT true,
    updated_at  timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX menu_categories_name ON menu_categories (business_id, lower(name)) WHERE active;

CREATE TABLE menu_items (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    business_id     uuid NOT NULL REFERENCES businesses(id),
    code            text NOT NULL CHECK (code ~ '^[A-Za-z0-9_-]{1,20}$'),
    name            text NOT NULL CHECK (length(name) BETWEEN 1 AND 80),
    name_hi         text NOT NULL DEFAULT '',
    category_id     uuid NOT NULL REFERENCES menu_categories(id),
    kitchen_id      uuid REFERENCES kitchens(id),
    is_veg          boolean NOT NULL DEFAULT true,
    tax_bps         int CHECK (tax_bps BETWEEN 0 AND 2800),            -- null = the outlet's default rate
    price_dine_in   bigint NOT NULL CHECK (price_dine_in >= 0),
    price_takeaway  bigint CHECK (price_takeaway >= 0),                -- null = falls back (see Menu.priceFor)
    price_delivery  bigint CHECK (price_delivery >= 0),
    price_swiggy    bigint CHECK (price_swiggy >= 0),
    price_zomato    bigint CHECK (price_zomato >= 0),
    image_url       text NOT NULL DEFAULT '',
    track_stock     boolean NOT NULL DEFAULT false,
    low_stock_alert bigint NOT NULL DEFAULT 0 CHECK (low_stock_alert >= 0),
    sort_order      int  NOT NULL DEFAULT 0,
    active          boolean NOT NULL DEFAULT true,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now()
);
-- codes stay unique even after an item is switched off: online orders are matched to the menu by code
CREATE UNIQUE INDEX menu_items_code ON menu_items (business_id, lower(code));
CREATE INDEX menu_items_category ON menu_items (category_id);

-- Sizes (Half / Full). A size's price replaces the item's price.
CREATE TABLE item_variants (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    business_id    uuid NOT NULL REFERENCES businesses(id),
    item_id        uuid NOT NULL REFERENCES menu_items(id),
    name           text NOT NULL CHECK (length(name) BETWEEN 1 AND 40),
    name_hi        text NOT NULL DEFAULT '',
    price_dine_in  bigint NOT NULL CHECK (price_dine_in >= 0),
    price_takeaway bigint CHECK (price_takeaway >= 0),
    price_delivery bigint CHECK (price_delivery >= 0),
    price_swiggy   bigint CHECK (price_swiggy >= 0),
    price_zomato   bigint CHECK (price_zomato >= 0),
    sort_order     int  NOT NULL DEFAULT 0,
    active         boolean NOT NULL DEFAULT true,
    updated_at     timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX item_variants_item ON item_variants (item_id);

CREATE TABLE addon_groups (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    business_id uuid NOT NULL REFERENCES businesses(id),
    name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 40),
    name_hi     text NOT NULL DEFAULT '',
    min_select  int  NOT NULL DEFAULT 0 CHECK (min_select BETWEEN 0 AND 30),
    max_select  int  NOT NULL DEFAULT 1 CHECK (max_select BETWEEN 0 AND 30),   -- 0 = no limit
    sort_order  int  NOT NULL DEFAULT 0,
    active      boolean NOT NULL DEFAULT true,
    updated_at  timestamptz NOT NULL DEFAULT now(),
    CHECK (max_select = 0 OR max_select >= min_select)
);

CREATE TABLE addons (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    business_id uuid NOT NULL REFERENCES businesses(id),
    group_id    uuid NOT NULL REFERENCES addon_groups(id),
    name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 40),
    name_hi     text NOT NULL DEFAULT '',
    price       bigint NOT NULL DEFAULT 0 CHECK (price >= 0),                  -- per unit of the item
    is_veg      boolean NOT NULL DEFAULT true,
    sort_order  int  NOT NULL DEFAULT 0,
    active      boolean NOT NULL DEFAULT true,
    updated_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX addons_group ON addons (group_id);

CREATE TABLE item_addon_groups (
    item_id     uuid NOT NULL REFERENCES menu_items(id),
    group_id    uuid NOT NULL REFERENCES addon_groups(id),
    business_id uuid NOT NULL REFERENCES businesses(id),
    sort_order  int  NOT NULL DEFAULT 0,
    PRIMARY KEY (item_id, group_id)
);

-- ================================================================ outlet: printers, kitchens, overrides

CREATE TABLE printers (
    id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id         uuid NOT NULL REFERENCES outlets(id),
    name              text NOT NULL CHECK (length(name) BETWEEN 1 AND 40),
    -- NETWORK / BLUETOOTH: printed by an Android counter; WINDOWS: by the Windows print helper (installed printer name)
    connection        text NOT NULL CHECK (connection IN ('NETWORK', 'BLUETOOTH', 'WINDOWS')),
    address           text NOT NULL DEFAULT '' CHECK (length(address) <= 120),
    port              int  NOT NULL DEFAULT 9100 CHECK (port BETWEEN 1 AND 65535),
    paper_mm          int  NOT NULL DEFAULT 80 CHECK (paper_mm IN (58, 80)),
    station_device_id uuid REFERENCES devices(id),                            -- the device that prints for it
    is_bill_printer   boolean NOT NULL DEFAULT false,
    active            boolean NOT NULL DEFAULT true,
    updated_at        timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX printers_outlet ON printers (outlet_id);

CREATE TABLE outlet_kitchens (
    outlet_id      uuid NOT NULL REFERENCES outlets(id),
    kitchen_id     uuid NOT NULL REFERENCES kitchens(id),
    printer_id     uuid REFERENCES printers(id),
    print_kot      boolean NOT NULL DEFAULT true,
    show_on_screen boolean NOT NULL DEFAULT true,
    updated_at     timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (outlet_id, kitchen_id)
);

-- What one outlet changes on the shared menu. A missing row means "as the menu says, available".
CREATE TABLE outlet_item_settings (
    outlet_id      uuid NOT NULL REFERENCES outlets(id),
    item_id        uuid NOT NULL REFERENCES menu_items(id),
    available      boolean NOT NULL DEFAULT true,          -- false = out of stock today (also switched off online)
    hidden         boolean NOT NULL DEFAULT false,         -- not sold at this outlet at all
    price_dine_in  bigint CHECK (price_dine_in >= 0),
    price_takeaway bigint CHECK (price_takeaway >= 0),
    price_delivery bigint CHECK (price_delivery >= 0),
    price_swiggy   bigint CHECK (price_swiggy >= 0),
    price_zomato   bigint CHECK (price_zomato >= 0),
    tax_bps        int CHECK (tax_bps BETWEEN 0 AND 2800),
    kitchen_id     uuid REFERENCES kitchens(id),
    stock_qty      bigint NOT NULL DEFAULT 0,
    updated_at     timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (outlet_id, item_id)
);

CREATE TABLE outlet_variant_settings (
    outlet_id      uuid NOT NULL REFERENCES outlets(id),
    variant_id     uuid NOT NULL REFERENCES item_variants(id),
    available      boolean NOT NULL DEFAULT true,
    price_dine_in  bigint CHECK (price_dine_in >= 0),
    price_takeaway bigint CHECK (price_takeaway >= 0),
    price_delivery bigint CHECK (price_delivery >= 0),
    price_swiggy   bigint CHECK (price_swiggy >= 0),
    price_zomato   bigint CHECK (price_zomato >= 0),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (outlet_id, variant_id)
);

-- ================================================================ outlet: floor and riders

CREATE TABLE table_areas (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id  uuid NOT NULL REFERENCES outlets(id),
    name       text NOT NULL CHECK (length(name) BETWEEN 1 AND 40),
    sort_order int  NOT NULL DEFAULT 0,
    active     boolean NOT NULL DEFAULT true
);
CREATE UNIQUE INDEX table_areas_name ON table_areas (outlet_id, lower(name)) WHERE active;

CREATE TABLE dining_tables (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id  uuid NOT NULL REFERENCES outlets(id),
    area_id    uuid NOT NULL REFERENCES table_areas(id),
    name       text NOT NULL CHECK (length(name) BETWEEN 1 AND 20),
    capacity   int  NOT NULL DEFAULT 4 CHECK (capacity BETWEEN 1 AND 99),
    sort_order int  NOT NULL DEFAULT 0,
    active     boolean NOT NULL DEFAULT true
);
CREATE UNIQUE INDEX dining_tables_name ON dining_tables (outlet_id, lower(name)) WHERE active;

CREATE TABLE delivery_persons (
    id        uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id uuid NOT NULL REFERENCES outlets(id),
    name      text NOT NULL CHECK (length(name) BETWEEN 1 AND 60),
    phone     text NOT NULL DEFAULT '',
    active    boolean NOT NULL DEFAULT true
);

-- ================================================================ outlet: day, numbering

CREATE TABLE work_periods (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id     uuid NOT NULL REFERENCES outlets(id),
    opened_at     timestamptz NOT NULL DEFAULT now(),
    opened_by     uuid NOT NULL REFERENCES staff(id),
    opening_cash  bigint NOT NULL CHECK (opening_cash >= 0),
    closed_at     timestamptz,
    closed_by     uuid REFERENCES staff(id),
    expected_cash bigint,
    counted_cash  bigint CHECK (counted_cash >= 0),
    note          text NOT NULL DEFAULT ''
);
CREATE UNIQUE INDEX work_periods_one_open ON work_periods (outlet_id) WHERE closed_at IS NULL;
CREATE INDEX work_periods_outlet ON work_periods (outlet_id, opened_at DESC);

-- Gapless counters: taken with UPDATE ... RETURNING inside the business transaction, so a rollback returns the number.
CREATE TABLE outlet_sequences (
    outlet_id uuid NOT NULL REFERENCES outlets(id),
    name      text NOT NULL,
    next      bigint NOT NULL CHECK (next >= 1),
    PRIMARY KEY (outlet_id, name)
);

-- ================================================================ customers

CREATE TABLE customers (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    business_id    uuid NOT NULL REFERENCES businesses(id),
    name           text NOT NULL CHECK (length(name) BETWEEN 1 AND 60),
    phone          text NOT NULL CHECK (phone ~ '^[6-9][0-9]{9}$'),
    address        text NOT NULL DEFAULT '',
    gstin          text NOT NULL DEFAULT '',
    active         boolean NOT NULL DEFAULT true,
    msg_consent_at timestamptz,
    msg_opt_out    boolean NOT NULL DEFAULT false,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    UNIQUE (business_id, phone)
);

-- Credit and wallet are per outlet, so each outlet's books balance on their own.
CREATE TABLE customer_accounts (
    outlet_id      uuid NOT NULL REFERENCES outlets(id),
    customer_id    uuid NOT NULL REFERENCES customers(id),
    is_credit      boolean NOT NULL DEFAULT false,
    credit_limit   bigint NOT NULL DEFAULT 0 CHECK (credit_limit >= 0),        -- 0 = no limit
    outstanding    bigint NOT NULL DEFAULT 0,
    wallet_balance bigint NOT NULL DEFAULT 0 CHECK (wallet_balance >= 0),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (outlet_id, customer_id)
);
CREATE INDEX customer_accounts_credit ON customer_accounts (outlet_id) WHERE is_credit;

-- ================================================================ orders, KOTs, bills, payments

CREATE TABLE orders (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id          uuid NOT NULL REFERENCES outlets(id),
    order_no           bigint NOT NULL,
    type               text NOT NULL CHECK (type IN ('DINE_IN', 'TAKEAWAY', 'DELIVERY', 'SWIGGY', 'ZOMATO', 'EXPRESS')),
    table_id           uuid REFERENCES dining_tables(id),
    status             text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'BILLED', 'SETTLED', 'CANCELLED', 'MERGED')),
    waiter_id          uuid REFERENCES staff(id),
    created_by         uuid REFERENCES staff(id),                              -- null: created by Tellex (auto-accepted online order)
    device_id          uuid REFERENCES devices(id),
    customer_id        uuid REFERENCES customers(id),
    customer_name      text NOT NULL DEFAULT '',
    customer_phone     text NOT NULL DEFAULT '',
    delivery_address   text NOT NULL DEFAULT '',
    delivery_person_id uuid REFERENCES delivery_persons(id),
    platform_ref       text NOT NULL DEFAULT '',
    guests             int  NOT NULL DEFAULT 0 CHECK (guests BETWEEN 0 AND 99),
    note               text NOT NULL DEFAULT '',
    work_period_id     uuid NOT NULL REFERENCES work_periods(id),
    bill_id            uuid,                                                   -- FK added below
    bill_requested_at  timestamptz,
    agg_order_id       bigint REFERENCES agg_orders(id),
    version            int  NOT NULL DEFAULT 1,                                -- bumped on every change; stale screens are told to refresh
    created_at         timestamptz NOT NULL DEFAULT now(),
    updated_at         timestamptz NOT NULL DEFAULT now(),
    CHECK (type <> 'DINE_IN' OR table_id IS NOT NULL)
);
-- two waiters opening the same table at the same moment get one order, never two
CREATE UNIQUE INDEX orders_one_per_table ON orders (table_id) WHERE status IN ('OPEN', 'BILLED') AND table_id IS NOT NULL;
CREATE UNIQUE INDEX orders_no ON orders (work_period_id, order_no);
CREATE UNIQUE INDEX orders_agg ON orders (agg_order_id) WHERE agg_order_id IS NOT NULL;
CREATE INDEX orders_running ON orders (outlet_id) WHERE status IN ('OPEN', 'BILLED');
CREATE INDEX orders_time ON orders (outlet_id, created_at);

CREATE TABLE kots (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id      uuid NOT NULL REFERENCES outlets(id),
    order_id       uuid NOT NULL REFERENCES orders(id),
    kot_no         bigint NOT NULL,
    kitchen_id     uuid REFERENCES kitchens(id),
    work_period_id uuid NOT NULL REFERENCES work_periods(id),
    status         text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'CANCELLED', 'DELETED')),
    is_nc          boolean NOT NULL DEFAULT false,
    nc_reason      text NOT NULL DEFAULT '',
    reason         text NOT NULL DEFAULT '',
    approver_id    uuid REFERENCES staff(id),
    created_by     uuid REFERENCES staff(id),                                  -- null: created by Tellex
    -- the sender's request id: a retry after a network drop finds these KOTs instead of making new ones
    request_id     text NOT NULL CHECK (length(request_id) BETWEEN 8 AND 80),
    request_idx    int  NOT NULL,
    kitchen_status text NOT NULL DEFAULT 'NEW' CHECK (kitchen_status IN ('NEW', 'PREPARING', 'READY', 'SERVED')),
    started_at     timestamptz,
    ready_at       timestamptz,
    created_at     timestamptz NOT NULL DEFAULT now(),
    UNIQUE (outlet_id, request_id, request_idx)
);
CREATE UNIQUE INDEX kots_no ON kots (work_period_id, kot_no);
CREATE INDEX kots_order ON kots (order_id);
CREATE INDEX kots_queue ON kots (outlet_id, work_period_id) WHERE status = 'ACTIVE' AND kitchen_status <> 'SERVED';

CREATE TABLE order_items (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id     uuid NOT NULL REFERENCES outlets(id),
    order_id      uuid NOT NULL REFERENCES orders(id),
    menu_item_id  uuid REFERENCES menu_items(id),                            -- null: an online item not on our menu
    variant_id    uuid REFERENCES item_variants(id),
    name          text NOT NULL,
    name_hi       text NOT NULL DEFAULT '',
    variant_name  text NOT NULL DEFAULT '',
    is_veg        boolean NOT NULL DEFAULT true,
    unit_price    bigint NOT NULL CHECK (unit_price >= 0),                   -- includes the size and add-ons, frozen
    tax_bps       int  NOT NULL CHECK (tax_bps BETWEEN 0 AND 2800),
    qty           int  NOT NULL CHECK (qty BETWEEN 1 AND 999),
    note          text NOT NULL DEFAULT '',
    kitchen_id    uuid REFERENCES kitchens(id),
    kot_id        uuid REFERENCES kots(id),                                  -- null = not sent to the kitchen yet
    is_nc         boolean NOT NULL DEFAULT false,
    status        text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'CANCELLED')),
    cancel_reason text NOT NULL DEFAULT '',
    cancelled_by  uuid REFERENCES staff(id),
    cancelled_at  timestamptz,
    addons        jsonb NOT NULL DEFAULT '[]',                               -- [{id,name,price,nameHi}] frozen
    line_seq      bigint GENERATED ALWAYS AS IDENTITY,                       -- the order lines were added in
    created_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX order_items_order ON order_items (order_id);
CREATE INDEX order_items_kot ON order_items (kot_id);

CREATE TABLE bills (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id          uuid NOT NULL REFERENCES outlets(id),
    -- '' = the outlet's main series; an offline counter uses its own series (its label, e.g. C1). GST allows several.
    series             text NOT NULL DEFAULT '' CHECK (series ~ '^[A-Z0-9]{0,6}$'),
    fy                 text NOT NULL CHECK (fy ~ '^[0-9]{4}-[0-9]{2}$'),
    bill_no            bigint NOT NULL CHECK (bill_no >= 1),
    bill_label         text NOT NULL,
    order_type         text NOT NULL,
    table_label        text NOT NULL DEFAULT '',
    customer_id        uuid REFERENCES customers(id),
    customer_name      text NOT NULL DEFAULT '',
    customer_phone     text NOT NULL DEFAULT '',
    customer_gstin     text NOT NULL DEFAULT '',
    items_gross        bigint NOT NULL,
    discount           bigint NOT NULL DEFAULT 0 CHECK (discount >= 0),
    discount_label     text NOT NULL DEFAULT '',
    discount_reason    text NOT NULL DEFAULT '',
    charges            bigint NOT NULL DEFAULT 0,
    taxable            bigint NOT NULL,
    cgst               bigint NOT NULL DEFAULT 0,
    sgst               bigint NOT NULL DEFAULT 0,
    igst               bigint NOT NULL DEFAULT 0,
    round_off          bigint NOT NULL DEFAULT 0,
    total              bigint NOT NULL CHECK (total >= 0),
    nc_value           bigint NOT NULL DEFAULT 0,
    items              jsonb NOT NULL DEFAULT '[]',
    tax_rows           jsonb NOT NULL DEFAULT '[]',
    charge_lines       jsonb NOT NULL DEFAULT '[]',
    status             text NOT NULL DEFAULT 'UNPAID' CHECK (status IN ('UNPAID', 'PAID', 'VOID')),
    void_reason        text NOT NULL DEFAULT '',
    void_by            uuid REFERENCES staff(id),
    void_at            timestamptz,
    print_count        int  NOT NULL DEFAULT 0,
    work_period_id     uuid NOT NULL REFERENCES work_periods(id),
    created_by         uuid NOT NULL REFERENCES staff(id),
    device_id          uuid REFERENCES devices(id),
    delivery_person_id uuid REFERENCES delivery_persons(id),
    platform_ref       text NOT NULL DEFAULT '',
    offline            boolean NOT NULL DEFAULT false,                       -- made on a counter while it was offline
    created_at         timestamptz NOT NULL DEFAULT now(),
    settled_at         timestamptz,
    uploaded_at        timestamptz,
    UNIQUE (outlet_id, series, fy, bill_no)
);
CREATE INDEX bills_time ON bills (outlet_id, created_at);
CREATE INDEX bills_day ON bills (work_period_id);
CREATE INDEX bills_unpaid ON bills (outlet_id) WHERE status = 'UNPAID';
ALTER TABLE orders ADD CONSTRAINT orders_bill_fk FOREIGN KEY (bill_id) REFERENCES bills(id);

CREATE TABLE bill_orders (
    bill_id   uuid NOT NULL REFERENCES bills(id),
    order_id  uuid NOT NULL REFERENCES orders(id),
    outlet_id uuid NOT NULL REFERENCES outlets(id),
    PRIMARY KEY (bill_id, order_id)
);
CREATE INDEX bill_orders_order ON bill_orders (order_id);

CREATE TABLE payments (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id      uuid NOT NULL REFERENCES outlets(id),
    bill_id        uuid NOT NULL REFERENCES bills(id),
    mode           text NOT NULL CHECK (mode IN ('CASH', 'CARD', 'UPI', 'CREDIT', 'WALLET', 'ONLINE')),
    amount         bigint NOT NULL CHECK (amount > 0),
    reference      text NOT NULL DEFAULT '',
    customer_id    uuid REFERENCES customers(id),
    work_period_id uuid NOT NULL REFERENCES work_periods(id),
    created_by     uuid NOT NULL REFERENCES staff(id),
    request_id     text NOT NULL CHECK (length(request_id) BETWEEN 8 AND 80),
    request_idx    int  NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),
    UNIQUE (bill_id, request_id, request_idx)
);
CREATE INDEX payments_bill ON payments (bill_id);
CREATE INDEX payments_day ON payments (work_period_id);
CREATE INDEX payments_customer ON payments (customer_id) WHERE customer_id IS NOT NULL;

CREATE TABLE wallet_txns (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id   uuid NOT NULL REFERENCES outlets(id),
    customer_id uuid NOT NULL REFERENCES customers(id),
    type        text NOT NULL CHECK (type IN ('TOPUP', 'BONUS', 'SPEND', 'REFUND')),
    amount      bigint NOT NULL CHECK (amount <> 0),                         -- + into the wallet, - spent
    bill_id     uuid REFERENCES bills(id),
    note        text NOT NULL DEFAULT '',
    created_by  uuid NOT NULL REFERENCES staff(id),
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX wallet_txns_customer ON wallet_txns (outlet_id, customer_id, created_at);

-- ================================================================ expenses, stock, ledger

CREATE TABLE expense_heads (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    business_id uuid NOT NULL REFERENCES businesses(id),
    name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 40),
    active      boolean NOT NULL DEFAULT true
);
CREATE UNIQUE INDEX expense_heads_name ON expense_heads (business_id, lower(name)) WHERE active;

CREATE TABLE expense_vouchers (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id      uuid NOT NULL REFERENCES outlets(id),
    voucher_no     bigint NOT NULL,
    head_id        uuid NOT NULL REFERENCES expense_heads(id),
    spent_at       timestamptz NOT NULL,
    amount         bigint NOT NULL CHECK (amount > 0),
    mode           text NOT NULL CHECK (mode IN ('CASH', 'CARD', 'UPI')),
    paid_to        text NOT NULL DEFAULT '',
    note           text NOT NULL DEFAULT '',
    deleted        boolean NOT NULL DEFAULT false,
    work_period_id uuid REFERENCES work_periods(id),
    created_by     uuid NOT NULL REFERENCES staff(id),
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    UNIQUE (outlet_id, voucher_no)
);
CREATE INDEX expense_vouchers_time ON expense_vouchers (outlet_id, spent_at);

CREATE TABLE stock_txns (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id  uuid NOT NULL REFERENCES outlets(id),
    item_id    uuid NOT NULL REFERENCES menu_items(id),
    type       text NOT NULL CHECK (type IN ('IN', 'OUT', 'SALE', 'SALE_REVERSAL', 'ADJUST')),
    qty        bigint NOT NULL,                                              -- signed
    reason     text NOT NULL DEFAULT '',
    ref_id     uuid,
    created_by uuid NOT NULL REFERENCES staff(id),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX stock_txns_item ON stock_txns (outlet_id, item_id, created_at);
CREATE INDEX stock_txns_time ON stock_txns (outlet_id, created_at);

-- Double entry. Every business event writes one balanced journal (rows sharing txn_id).
CREATE TABLE ledger_entries (
    id        bigserial PRIMARY KEY,
    outlet_id uuid NOT NULL REFERENCES outlets(id),
    txn_id    uuid NOT NULL,
    at        timestamptz NOT NULL,
    account   text NOT NULL,
    debit     bigint NOT NULL DEFAULT 0 CHECK (debit >= 0),
    credit    bigint NOT NULL DEFAULT 0 CHECK (credit >= 0),
    ref_type  text NOT NULL,
    ref_id    text NOT NULL,
    narration text NOT NULL DEFAULT '',
    CHECK (debit = 0 OR credit = 0)
);
CREATE INDEX ledger_account ON ledger_entries (outlet_id, account, at);
CREATE INDEX ledger_ref ON ledger_entries (outlet_id, ref_type, ref_id);
CREATE INDEX ledger_txn ON ledger_entries (txn_id);

-- checked at commit: a journal whose debits and credits differ never gets in
CREATE OR REPLACE FUNCTION ledger_check_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE d bigint; c bigint;
BEGIN
    SELECT coalesce(sum(debit), 0), coalesce(sum(credit), 0) INTO d, c FROM ledger_entries WHERE txn_id = NEW.txn_id;
    IF d <> c THEN RAISE EXCEPTION 'unbalanced journal % (debit %, credit %)', NEW.txn_id, d, c USING ERRCODE = '23514'; END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER ledger_balanced AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_check_balanced();

-- books are corrected with a reversing journal, never by editing
CREATE OR REPLACE FUNCTION ledger_no_update() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'ledger entries cannot be changed; post a reversing journal' USING ERRCODE = '42501'; END $$;
CREATE TRIGGER ledger_immutable BEFORE UPDATE ON ledger_entries FOR EACH ROW EXECUTE FUNCTION ledger_no_update();

-- ================================================================ audit: who approved, and what was touched

ALTER TABLE cloud_audit
    ADD COLUMN actor_name    text NOT NULL DEFAULT '',
    ADD COLUMN approver_id   uuid,
    ADD COLUMN approver_name text NOT NULL DEFAULT '',
    ADD COLUMN entity        text NOT NULL DEFAULT '',
    ADD COLUMN entity_id     text NOT NULL DEFAULT '';

-- ================================================================ row-level security

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['kitchens', 'menu_categories', 'menu_items', 'item_variants', 'addon_groups', 'addons',
                             'item_addon_groups', 'customers', 'expense_heads'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY %I ON %I USING (can_see_business(business_id)) WITH CHECK (can_see_business(business_id))', t || '_all', t);
    END LOOP;
    FOREACH t IN ARRAY ARRAY['printers', 'outlet_kitchens', 'outlet_item_settings', 'outlet_variant_settings', 'table_areas',
                             'dining_tables', 'delivery_persons', 'work_periods', 'outlet_sequences', 'customer_accounts',
                             'orders', 'kots', 'order_items', 'bills', 'bill_orders', 'payments', 'wallet_txns',
                             'expense_vouchers', 'stock_txns', 'ledger_entries'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY %I ON %I USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id))', t || '_all', t);
    END LOOP;
END $$;
