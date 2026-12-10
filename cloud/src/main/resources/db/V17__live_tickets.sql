-- One-use passes for the live connection, for a website served from another address than the API (no shared
-- domain yet): the website asks for a pass through its own address (where its sign-in cookie lives), then opens the
-- live connection straight to the API with it. A pass lasts 30 seconds and works once; only its hash is kept.
CREATE TABLE live_tickets (
    hash       text PRIMARY KEY,
    outlet_id  uuid NOT NULL REFERENCES outlets(id) ON DELETE CASCADE,
    device_id  uuid,
    account_id uuid,
    expires_at timestamptz NOT NULL,
    CHECK ((device_id IS NULL) <> (account_id IS NULL))
);
CREATE INDEX live_tickets_expiry_idx ON live_tickets (expires_at);
