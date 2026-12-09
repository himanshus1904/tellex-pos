-- v2.1: Zomato / Swiggy orders through the restaurant's own integrator account.

-- One integrator connection per outlet (the restaurant's own account; secrets encrypted with the server key).
CREATE TABLE outlet_channels (
    outlet_id        uuid PRIMARY KEY REFERENCES outlets(id),
    provider         text NOT NULL,                  -- URBANPIPER | GENERIC
    api_base         text NOT NULL DEFAULT '',
    username         text NOT NULL DEFAULT '',
    secret_enc       text NOT NULL DEFAULT '',
    store_ref        text NOT NULL DEFAULT '',       -- the integrator's id for this outlet
    hook_token_hash  text NOT NULL,                  -- the integrator calls our webhook with this token
    auto_accept      boolean NOT NULL DEFAULT false,
    auto_accept_secs int NOT NULL DEFAULT 90,
    escalate_secs    int NOT NULL DEFAULT 45,
    prep_minutes     int NOT NULL DEFAULT 20,
    enabled          boolean NOT NULL DEFAULT true,
    status           text NOT NULL DEFAULT 'NOT_CHECKED',
    status_msg       text NOT NULL DEFAULT '',
    updated_at       timestamptz NOT NULL DEFAULT now()
);

-- Every aggregator order, saved before the webhook is answered.
CREATE TABLE agg_orders (
    id              bigserial PRIMARY KEY,
    outlet_id       uuid NOT NULL REFERENCES outlets(id),
    platform        text NOT NULL,                   -- ZOMATO | SWIGGY | OTHER
    external_id     text NOT NULL,                   -- the platform's order id
    integrator_id   text NOT NULL DEFAULT '',        -- the integrator's own order id (for status calls)
    state           text NOT NULL,                   -- NEW ACCEPTED REJECTED READY DISPATCHED COMPLETED CANCELLED TIMED_OUT
    order_json      jsonb NOT NULL,                  -- normalised order sent to the device
    raw             jsonb NOT NULL,                  -- exactly what the integrator sent (disputes)
    received_at     timestamptz NOT NULL DEFAULT now(),
    accept_by       timestamptz,
    device_got_at   timestamptz,                     -- the main device confirmed it saved the order
    acted_by        text NOT NULL DEFAULT '',
    acted_at        timestamptz,
    alerted_at      timestamptz,
    updated_at      timestamptz NOT NULL DEFAULT now(),
    UNIQUE (outlet_id, platform, external_id)
);
CREATE INDEX agg_orders_feed_idx ON agg_orders (outlet_id, updated_at);
CREATE INDEX agg_orders_state_idx ON agg_orders (state, received_at);

CREATE TABLE agg_events (
    id          bigserial PRIMARY KEY,
    order_id    bigint NOT NULL REFERENCES agg_orders(id),
    at          timestamptz NOT NULL DEFAULT now(),
    kind        text NOT NULL,                       -- RECEIVED DEVICE_GOT ACCEPT REJECT READY ... CALL_OK CALL_FAILED
    actor       text NOT NULL DEFAULT '',
    details     text NOT NULL DEFAULT ''
);
CREATE INDEX agg_events_order_idx ON agg_events (order_id, id);

-- Calls to the integrator (accept, reject, ready, store on/off…), retried until they succeed or stop mattering.
CREATE TABLE agg_outbox (
    id           bigserial PRIMARY KEY,
    outlet_id    uuid NOT NULL REFERENCES outlets(id),
    order_id     bigint REFERENCES agg_orders(id),
    action       text NOT NULL,
    payload      jsonb NOT NULL,
    status       text NOT NULL DEFAULT 'PENDING',     -- PENDING DONE FAILED
    attempts     int NOT NULL DEFAULT 0,
    next_at      timestamptz NOT NULL DEFAULT now(),
    last_error   text NOT NULL DEFAULT '',
    created_at   timestamptz NOT NULL DEFAULT now(),
    done_at      timestamptz
);
CREATE INDEX agg_outbox_due_idx ON agg_outbox (status, next_at);

ALTER TABLE outlet_channels ENABLE ROW LEVEL SECURITY;   ALTER TABLE outlet_channels FORCE ROW LEVEL SECURITY;
ALTER TABLE agg_orders ENABLE ROW LEVEL SECURITY;        ALTER TABLE agg_orders FORCE ROW LEVEL SECURITY;
ALTER TABLE agg_outbox ENABLE ROW LEVEL SECURITY;        ALTER TABLE agg_outbox FORCE ROW LEVEL SECURITY;
CREATE POLICY channels_all ON outlet_channels USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY agg_orders_all ON agg_orders USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY agg_outbox_all ON agg_outbox USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
