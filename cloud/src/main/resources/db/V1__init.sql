-- Tellex Cloud schema v1.
-- Tenant data is protected twice: every query is scoped in code, and PostgreSQL row-level security
-- (FORCE'd, so it also applies to the table owner) only shows rows of outlets the current account or
-- device belongs to. The request sets app.account_id / app.outlet_id with SET LOCAL inside its transaction.


CREATE TABLE accounts (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    phone       text NOT NULL UNIQUE,
    name        text NOT NULL DEFAULT '',
    created_at  timestamptz NOT NULL DEFAULT now(),
    disabled    boolean NOT NULL DEFAULT false
);

CREATE TABLE otp_requests (
    id          bigserial PRIMARY KEY,
    phone       text NOT NULL,
    code_hash   text NOT NULL,
    ip          text NOT NULL DEFAULT '',
    attempts    int  NOT NULL DEFAULT 0,
    used        boolean NOT NULL DEFAULT false,
    expires_at  timestamptz NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX otp_phone_idx ON otp_requests (phone, created_at DESC);
CREATE INDEX otp_ip_idx ON otp_requests (ip, created_at DESC);

CREATE TABLE sessions (
    token_hash  text PRIMARY KEY,
    account_id  uuid NOT NULL REFERENCES accounts(id),
    created_at  timestamptz NOT NULL DEFAULT now(),
    expires_at  timestamptz NOT NULL,
    revoked     boolean NOT NULL DEFAULT false,
    user_agent  text NOT NULL DEFAULT ''
);
CREATE INDEX sessions_account_idx ON sessions (account_id);

CREATE TABLE outlets (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    name          text NOT NULL,
    created_by    uuid NOT NULL REFERENCES accounts(id),
    created_at    timestamptz NOT NULL DEFAULT now(),
    -- bumped on every main-device registration; rows written by a newer device always win
    epoch         int  NOT NULL DEFAULT 0,
    main_device   uuid,
    -- licence: Tellex sets the plan; a key issued for the main device is picked up by it automatically
    plan          text NOT NULL DEFAULT '',
    plan_expires  date,
    license_key   text NOT NULL DEFAULT '',
    addons        text NOT NULL DEFAULT '',
    note          text NOT NULL DEFAULT ''
);

CREATE TABLE outlet_members (
    outlet_id   uuid NOT NULL REFERENCES outlets(id),
    account_id  uuid NOT NULL REFERENCES accounts(id),
    role        text NOT NULL CHECK (role IN ('OWNER', 'MANAGER', 'ACCOUNTANT')),
    added_by    uuid REFERENCES accounts(id),
    added_at    timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (outlet_id, account_id)
);
CREATE INDEX members_account_idx ON outlet_members (account_id);

CREATE TABLE devices (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id      uuid NOT NULL REFERENCES outlets(id),
    token_hash     text NOT NULL UNIQUE,
    name           text NOT NULL DEFAULT '',
    device_code    text NOT NULL DEFAULT '',
    app_version    text NOT NULL DEFAULT '',
    epoch          int  NOT NULL,
    registered_by  uuid REFERENCES accounts(id),
    registered_at  timestamptz NOT NULL DEFAULT now(),
    revoked_at     timestamptz,
    last_seen      timestamptz,
    last_ip        text NOT NULL DEFAULT ''
);
CREATE INDEX devices_outlet_idx ON devices (outlet_id);

-- Every synced row of every outlet, as the device last sent it.
CREATE TABLE sync_rows (
    outlet_id    uuid NOT NULL REFERENCES outlets(id),
    tbl          text NOT NULL,
    row_key      text NOT NULL,
    data         jsonb,
    deleted      boolean NOT NULL DEFAULT false,
    epoch        int  NOT NULL,
    seq          bigint NOT NULL,
    snapshot     text NOT NULL DEFAULT '',
    updated_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (outlet_id, tbl, row_key)
);
CREATE INDEX sync_rows_bills_idx ON sync_rows (outlet_id, ((data->>'createdAt')::bigint)) WHERE tbl = 'bills';
CREATE INDEX sync_rows_payments_idx ON sync_rows (outlet_id, ((data->>'createdAt')::bigint)) WHERE tbl = 'payments';

CREATE TABLE sync_cursors (
    outlet_id     uuid NOT NULL REFERENCES outlets(id),
    device_id     uuid NOT NULL REFERENCES devices(id),
    confirmed_seq bigint NOT NULL DEFAULT 0,
    last_push_at  timestamptz,
    rows_total    bigint NOT NULL DEFAULT 0,
    last_error    text NOT NULL DEFAULT '',
    snapshot      text NOT NULL DEFAULT '',
    snapshot_seq  bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (outlet_id, device_id)
);

-- Changes made in the portal, waiting for the main device to apply them (menu, prices, staff, licence).
CREATE TABLE config_changes (
    id          bigserial PRIMARY KEY,
    outlet_id   uuid NOT NULL REFERENCES outlets(id),
    kind        text NOT NULL,
    payload     jsonb NOT NULL,
    created_by  uuid REFERENCES accounts(id),
    created_at  timestamptz NOT NULL DEFAULT now(),
    applied_at  timestamptz,
    result      text NOT NULL DEFAULT ''
);
CREATE INDEX config_changes_outlet_idx ON config_changes (outlet_id, id);

CREATE TABLE cloud_audit (
    id          bigserial PRIMARY KEY,
    at          timestamptz NOT NULL DEFAULT now(),
    account_id  uuid,
    outlet_id   uuid,
    action      text NOT NULL,
    details     text NOT NULL DEFAULT '',
    ip          text NOT NULL DEFAULT ''
);
CREATE INDEX cloud_audit_outlet_idx ON cloud_audit (outlet_id, at DESC);

-- ---------------------------------------------------------------- row-level security

CREATE OR REPLACE FUNCTION app_account() RETURNS uuid LANGUAGE sql STABLE AS
$$ SELECT NULLIF(current_setting('app.account_id', true), '')::uuid $$;
CREATE OR REPLACE FUNCTION app_outlet() RETURNS uuid LANGUAGE sql STABLE AS
$$ SELECT NULLIF(current_setting('app.outlet_id', true), '')::uuid $$;
CREATE OR REPLACE FUNCTION app_admin() RETURNS boolean LANGUAGE sql STABLE AS
$$ SELECT coalesce(current_setting('app.admin', true), '') = 'on' $$;

-- an outlet is visible to: the device acting for it, its members, and Tellex admins
CREATE OR REPLACE FUNCTION can_see_outlet(o uuid) RETURNS boolean LANGUAGE sql STABLE AS
$$ SELECT app_admin() OR o = app_outlet() OR EXISTS (SELECT 1 FROM outlet_members m WHERE m.outlet_id = o AND m.account_id = app_account()) $$;

ALTER TABLE outlets ENABLE ROW LEVEL SECURITY;          ALTER TABLE outlets FORCE ROW LEVEL SECURITY;
ALTER TABLE devices ENABLE ROW LEVEL SECURITY;          ALTER TABLE devices FORCE ROW LEVEL SECURITY;
ALTER TABLE sync_rows ENABLE ROW LEVEL SECURITY;        ALTER TABLE sync_rows FORCE ROW LEVEL SECURITY;
ALTER TABLE sync_cursors ENABLE ROW LEVEL SECURITY;     ALTER TABLE sync_cursors FORCE ROW LEVEL SECURITY;
ALTER TABLE config_changes ENABLE ROW LEVEL SECURITY;   ALTER TABLE config_changes FORCE ROW LEVEL SECURITY;

-- outlets: creating an outlet is allowed for any signed-in account (it becomes its owner)
CREATE POLICY outlets_read ON outlets FOR SELECT USING (can_see_outlet(id) OR created_by = app_account());
CREATE POLICY outlets_insert ON outlets FOR INSERT WITH CHECK (created_by = app_account());
CREATE POLICY outlets_update ON outlets FOR UPDATE USING (can_see_outlet(id));
CREATE POLICY devices_all ON devices USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY rows_all ON sync_rows USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY cursors_all ON sync_cursors USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY changes_all ON config_changes USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
