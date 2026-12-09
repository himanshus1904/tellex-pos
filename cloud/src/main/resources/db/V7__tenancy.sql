-- v3.0 cloud-first: businesses above outlets, Tellex super admins, restaurant staff with PINs, registered devices
-- of several kinds, staff sessions and manager approvals. The cloud is now the system of record.

-- ---------------------------------------------------------------- Tellex super admins

CREATE TABLE platform_admins (
    phone      text PRIMARY KEY,
    name       text NOT NULL DEFAULT '',
    active     boolean NOT NULL DEFAULT true,
    added_by   text NOT NULL DEFAULT '',
    added_at   timestamptz NOT NULL DEFAULT now()
);

-- switches the Tellex team can flip without a deploy (e.g. self sign-up on/off)
CREATE TABLE platform_settings (
    key        text PRIMARY KEY,
    value      text NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);
INSERT INTO platform_settings(key, value) VALUES ('signup_enabled', 'true'), ('trial_days', '14');

-- ---------------------------------------------------------------- businesses (a restaurant company; owns outlets, menu, staff)

CREATE TABLE businesses (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    name         text NOT NULL,
    legal_name   text NOT NULL DEFAULT '',
    city         text NOT NULL DEFAULT '',
    -- PENDING: self sign-up waiting for Tellex review (trial works); ACTIVE; STOPPED: no access at all
    status       text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('PENDING', 'ACTIVE', 'STOPPED')),
    source       text NOT NULL DEFAULT 'ADMIN' CHECK (source IN ('ADMIN', 'SIGNUP', 'LEGACY')),
    created_by   uuid REFERENCES accounts(id),
    created_at   timestamptz NOT NULL DEFAULT now(),
    reviewed_by  text NOT NULL DEFAULT '',
    reviewed_at  timestamptz,
    note         text NOT NULL DEFAULT ''
);

-- Owner / Manager / Accountant of the whole business. all_outlets = false limits them to the outlet_members rows.
CREATE TABLE business_members (
    business_id  uuid NOT NULL REFERENCES businesses(id),
    account_id   uuid NOT NULL REFERENCES accounts(id),
    role         text NOT NULL CHECK (role IN ('OWNER', 'MANAGER', 'ACCOUNTANT')),
    all_outlets  boolean NOT NULL DEFAULT true,
    added_by     uuid REFERENCES accounts(id),
    added_at     timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (business_id, account_id)
);
CREATE INDEX business_members_account_idx ON business_members (account_id);

-- Owners invited by Tellex before they ever logged in (the account row is made on invite; this records the invite).
CREATE TABLE invites (
    id           bigserial PRIMARY KEY,
    business_id  uuid NOT NULL REFERENCES businesses(id),
    phone        text NOT NULL,
    role         text NOT NULL,
    invited_by   text NOT NULL DEFAULT '',
    created_at   timestamptz NOT NULL DEFAULT now(),
    accepted_at  timestamptz
);

-- ---------------------------------------------------------------- outlets: belong to a business; profile and plan

ALTER TABLE outlets ADD COLUMN business_id uuid REFERENCES businesses(id);
-- old outlets (test data from the sync era) each become their own business
DO $$
DECLARE r record; b uuid;
BEGIN
  FOR r IN SELECT id, name, created_by FROM outlets WHERE business_id IS NULL LOOP
    INSERT INTO businesses(name, source, created_by) VALUES (r.name, 'LEGACY', r.created_by) RETURNING id INTO b;
    UPDATE outlets SET business_id = b WHERE id = r.id;
    INSERT INTO business_members(business_id, account_id, role)
      SELECT b, account_id, role FROM outlet_members WHERE outlet_id = r.id AND role = 'OWNER' ON CONFLICT DO NOTHING;
  END LOOP;
END $$;
ALTER TABLE outlets ALTER COLUMN business_id SET NOT NULL;
CREATE INDEX outlets_business_idx ON outlets (business_id);

ALTER TABLE outlets
    ADD COLUMN status          text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('TRIAL', 'ACTIVE', 'SUSPENDED')),
    ADD COLUMN max_devices     int  NOT NULL DEFAULT 15,
    ADD COLUMN timezone        text NOT NULL DEFAULT 'Asia/Kolkata',
    ADD COLUMN address         text NOT NULL DEFAULT '',
    ADD COLUMN phone           text NOT NULL DEFAULT '',
    ADD COLUMN email           text NOT NULL DEFAULT '',
    ADD COLUMN gstin           text NOT NULL DEFAULT '',
    ADD COLUMN fssai           text NOT NULL DEFAULT '',
    ADD COLUMN state_name      text NOT NULL DEFAULT '',
    ADD COLUMN bill_footer     text NOT NULL DEFAULT 'Thank you! Visit again.',
    ADD COLUMN bill_prefix     text NOT NULL DEFAULT '',
    ADD COLUMN bill_start_no   bigint NOT NULL DEFAULT 1,
    ADD COLUMN tax_mode        text NOT NULL DEFAULT 'GST_REGULAR',
    ADD COLUMN price_inclusive boolean NOT NULL DEFAULT false,
    ADD COLUMN inter_state     boolean NOT NULL DEFAULT false,
    ADD COLUMN default_tax_bps int  NOT NULL DEFAULT 500,
    ADD COLUMN round_off       boolean NOT NULL DEFAULT true,
    ADD COLUMN upi_id          text NOT NULL DEFAULT '',
    ADD COLUMN upi_name        text NOT NULL DEFAULT '',
    ADD COLUMN print_upi_qr    boolean NOT NULL DEFAULT true,
    ADD COLUMN setup_done      boolean NOT NULL DEFAULT false,
    ADD COLUMN updated_at      timestamptz NOT NULL DEFAULT now();

-- Counter / billing behaviour of one outlet (was pos_settings on the tablet).
CREATE TABLE outlet_settings (
    outlet_id               uuid PRIMARY KEY REFERENCES outlets(id),
    parcel_charge_type      text NOT NULL DEFAULT 'NONE' CHECK (parcel_charge_type IN ('NONE', 'FIXED', 'PERCENT')),
    parcel_charge_value     bigint NOT NULL DEFAULT 0,
    delivery_charge_type    text NOT NULL DEFAULT 'NONE' CHECK (delivery_charge_type IN ('NONE', 'FIXED', 'PERCENT')),
    delivery_charge_value   bigint NOT NULL DEFAULT 0,
    cashier_max_discount_bps int NOT NULL DEFAULT 1000,
    idle_lock_minutes       int  NOT NULL DEFAULT 10,
    auto_print_kot          boolean NOT NULL DEFAULT true,
    auto_print_bill         boolean NOT NULL DEFAULT true,
    bill_copies             int  NOT NULL DEFAULT 1,
    kot_copies              int  NOT NULL DEFAULT 1,
    block_out_of_stock      boolean NOT NULL DEFAULT false,
    owner_only_void         boolean NOT NULL DEFAULT true,
    wallet_bonus_bps        int  NOT NULL DEFAULT 0,
    avg_bill_target         bigint NOT NULL DEFAULT 0,
    discount_cap_bps        int  NOT NULL DEFAULT 500,
    report_email            text NOT NULL DEFAULT '',
    -- offline billing on a counter device stops after this many hours without reaching the cloud
    offline_limit_hours     int  NOT NULL DEFAULT 72,
    updated_at              timestamptz NOT NULL DEFAULT now()
);
INSERT INTO outlet_settings(outlet_id) SELECT id FROM outlets;

-- ---------------------------------------------------------------- staff (PIN users on registered devices; not website accounts)

CREATE TABLE staff (
    id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    business_id      uuid NOT NULL REFERENCES businesses(id),
    name             text NOT NULL,
    phone            text NOT NULL DEFAULT '',
    role             text NOT NULL CHECK (role IN ('OWNER', 'ADMIN', 'CASHIER', 'WAITER')),
    pin_hash         text NOT NULL DEFAULT '',
    pin_salt         text NOT NULL DEFAULT '',
    -- bumped on every PIN change so counter devices refresh their offline copy
    pin_version      int  NOT NULL DEFAULT 0,
    failed_attempts  int  NOT NULL DEFAULT 0,
    locked_until     timestamptz,
    all_outlets      boolean NOT NULL DEFAULT true,
    active           boolean NOT NULL DEFAULT true,
    account_id       uuid REFERENCES accounts(id),
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX staff_name_uq ON staff (business_id, lower(name)) WHERE active;
CREATE INDEX staff_business_idx ON staff (business_id);

CREATE TABLE staff_outlets (
    staff_id   uuid NOT NULL REFERENCES staff(id),
    outlet_id  uuid NOT NULL REFERENCES outlets(id),
    PRIMARY KEY (staff_id, outlet_id)
);
CREATE INDEX staff_outlets_outlet_idx ON staff_outlets (outlet_id);

-- ---------------------------------------------------------------- devices: several per outlet now, each of one kind

ALTER TABLE devices
    ADD COLUMN kind   text NOT NULL DEFAULT 'MAIN' CHECK (kind IN ('MAIN', 'COUNTER', 'WAITER', 'KITCHEN', 'DISPLAY', 'PRINTER', 'POS_WEB')),
    -- short unique label per outlet ("C1", "W3"): names the device's offline bill series
    ADD COLUMN label  text NOT NULL DEFAULT '',
    ADD COLUMN platform text NOT NULL DEFAULT '',
    ADD COLUMN pending_offline int NOT NULL DEFAULT 0;
ALTER TABLE devices ALTER COLUMN epoch SET DEFAULT 0;
CREATE UNIQUE INDEX devices_label_uq ON devices (outlet_id, label) WHERE label <> '' AND revoked_at IS NULL;

-- One-time registration codes made by an admin in the website; the app / helper / browser trades one for a device token.
CREATE TABLE device_codes (
    id          bigserial PRIMARY KEY,
    outlet_id   uuid NOT NULL REFERENCES outlets(id),
    code_hash   text NOT NULL UNIQUE,
    kind        text NOT NULL,
    name        text NOT NULL DEFAULT '',
    created_by  uuid REFERENCES accounts(id),
    created_at  timestamptz NOT NULL DEFAULT now(),
    expires_at  timestamptz NOT NULL,
    attempts    int  NOT NULL DEFAULT 0,
    used_at     timestamptz,
    device_id   uuid REFERENCES devices(id)
);
CREATE INDEX device_codes_outlet_idx ON device_codes (outlet_id, created_at DESC);

-- A staff member signed in on a device. Ends on logout, idle timeout, PIN change, staff off, or device revoke.
CREATE TABLE staff_sessions (
    token_hash    text PRIMARY KEY,
    staff_id      uuid NOT NULL REFERENCES staff(id),
    device_id     uuid NOT NULL REFERENCES devices(id),
    outlet_id     uuid NOT NULL REFERENCES outlets(id),
    created_at    timestamptz NOT NULL DEFAULT now(),
    last_active   timestamptz NOT NULL DEFAULT now(),
    idle_minutes  int  NOT NULL,
    revoked       boolean NOT NULL DEFAULT false
);
CREATE INDEX staff_sessions_device_idx ON staff_sessions (device_id) WHERE NOT revoked;
CREATE INDEX staff_sessions_staff_idx ON staff_sessions (staff_id) WHERE NOT revoked;

-- A manager's one-time permission for one action, valid two minutes, used once.
CREATE TABLE approvals (
    token_hash    text PRIMARY KEY,
    outlet_id     uuid NOT NULL REFERENCES outlets(id),
    perm          text NOT NULL,
    approver_id   uuid NOT NULL REFERENCES staff(id),
    requested_by  uuid REFERENCES staff(id),
    created_at    timestamptz NOT NULL DEFAULT now(),
    expires_at    timestamptz NOT NULL,
    used_at       timestamptz
);

-- failed PIN tries per device (slows down guessing across many staff names)
CREATE TABLE pin_failures (
    device_id  uuid NOT NULL,
    at         timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX pin_failures_idx ON pin_failures (device_id, at DESC);

ALTER TABLE cloud_audit ADD COLUMN business_id uuid, ADD COLUMN staff_id uuid, ADD COLUMN device_id uuid;
CREATE INDEX cloud_audit_business_idx ON cloud_audit (business_id, at DESC);

-- ---------------------------------------------------------------- row-level security

CREATE OR REPLACE FUNCTION app_business() RETURNS uuid LANGUAGE sql STABLE AS
$$ SELECT NULLIF(current_setting('app.business_id', true), '')::uuid $$;

-- a business is visible to: its members, a device (or its staff) of one of its outlets, and Tellex admins
CREATE OR REPLACE FUNCTION can_see_business(b uuid) RETURNS boolean LANGUAGE sql STABLE AS
$$ SELECT app_admin() OR b = app_business() OR EXISTS (SELECT 1 FROM business_members m WHERE m.business_id = b AND m.account_id = app_account()) $$;

ALTER TABLE businesses ENABLE ROW LEVEL SECURITY;      ALTER TABLE businesses FORCE ROW LEVEL SECURITY;
ALTER TABLE staff ENABLE ROW LEVEL SECURITY;           ALTER TABLE staff FORCE ROW LEVEL SECURITY;
ALTER TABLE staff_outlets ENABLE ROW LEVEL SECURITY;   ALTER TABLE staff_outlets FORCE ROW LEVEL SECURITY;
ALTER TABLE outlet_settings ENABLE ROW LEVEL SECURITY; ALTER TABLE outlet_settings FORCE ROW LEVEL SECURITY;
ALTER TABLE device_codes ENABLE ROW LEVEL SECURITY;    ALTER TABLE device_codes FORCE ROW LEVEL SECURITY;

CREATE POLICY businesses_read ON businesses FOR SELECT USING (can_see_business(id) OR created_by = app_account());
CREATE POLICY businesses_write ON businesses FOR UPDATE USING (can_see_business(id));
CREATE POLICY businesses_insert ON businesses FOR INSERT WITH CHECK (app_admin() OR created_by = app_account());
CREATE POLICY staff_all ON staff USING (can_see_business(business_id)) WITH CHECK (can_see_business(business_id));
CREATE POLICY staff_outlets_all ON staff_outlets USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY outlet_settings_all ON outlet_settings USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY device_codes_all ON device_codes USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));

-- outlets may now also be created by Tellex admins for a business, and are visible through business membership
DROP POLICY outlets_read ON outlets;
DROP POLICY outlets_insert ON outlets;
CREATE POLICY outlets_read ON outlets FOR SELECT USING (can_see_outlet(id) OR created_by = app_account() OR can_see_business(business_id));
CREATE POLICY outlets_insert ON outlets FOR INSERT WITH CHECK (app_admin() OR created_by = app_account());

-- the online-order event log had no row-level security (audit 2026-12-09)
ALTER TABLE agg_events ENABLE ROW LEVEL SECURITY; ALTER TABLE agg_events FORCE ROW LEVEL SECURITY;
CREATE POLICY agg_events_all ON agg_events USING (EXISTS (SELECT 1 FROM agg_orders o WHERE o.id = order_id)) WITH CHECK (EXISTS (SELECT 1 FROM agg_orders o WHERE o.id = order_id));
