-- Phase 6: customer messages (SMS / WhatsApp / RCS) are set up in the website and sent by the cloud.
-- The restaurant brings its own provider account; Tellex stores the key sealed with the server key (SecretBoxServer).

-- One connection per channel per outlet. [profile] is the provider's API described as an HttpProfile (JSON).
CREATE TABLE msg_connections (
    outlet_id      uuid NOT NULL REFERENCES outlets(id),
    channel        text NOT NULL CHECK (channel IN ('SMS', 'WHATSAPP', 'RCS')),
    enabled        boolean NOT NULL DEFAULT false,
    profile        text NOT NULL DEFAULT '{}' CHECK (length(profile) <= 20000),
    secret_enc     text NOT NULL DEFAULT '',
    user_name      text NOT NULL DEFAULT '' CHECK (length(user_name) <= 60),
    sender_id      text NOT NULL DEFAULT '' CHECK (length(sender_id) <= 20),
    entity_id      text NOT NULL DEFAULT '' CHECK (length(entity_id) <= 30),
    require_opt_in boolean NOT NULL DEFAULT false,
    status         text NOT NULL DEFAULT 'NOT_SET' CHECK (status IN ('NOT_SET', 'OK', 'FAILED')),
    status_msg     text NOT NULL DEFAULT '' CHECK (length(status_msg) <= 300),
    checked_at     timestamptz,
    last_ok_at     timestamptz,
    balance_text   text NOT NULL DEFAULT '' CHECK (length(balance_text) <= 60),
    fail_streak    int NOT NULL DEFAULT 0,
    updated_at     timestamptz NOT NULL DEFAULT now(),
    updated_by     uuid REFERENCES accounts(id),
    PRIMARY KEY (outlet_id, channel)
);

-- Per message type: on/off, the channels to try in order ("WHATSAPP,SMS"), a delay, and the owner's number for owner messages.
CREATE TABLE msg_events (
    outlet_id     uuid NOT NULL REFERENCES outlets(id),
    event         text NOT NULL CHECK (length(event) <= 40),
    enabled       boolean NOT NULL DEFAULT false,
    channels      text NOT NULL DEFAULT 'SMS' CHECK (length(channels) <= 40),
    delay_minutes int NOT NULL DEFAULT 0 CHECK (delay_minutes BETWEEN 0 AND 1440),
    to_phone      text NOT NULL DEFAULT '' CHECK (to_phone = '' OR to_phone ~ '^[6-9][0-9]{9}$'),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (outlet_id, event)
);

-- The wording (and the provider's template id) of one message type on one channel.
CREATE TABLE msg_templates (
    outlet_id   uuid NOT NULL REFERENCES outlets(id),
    event       text NOT NULL CHECK (length(event) <= 40),
    channel     text NOT NULL CHECK (channel IN ('SMS', 'WHATSAPP', 'RCS')),
    template_id text NOT NULL DEFAULT '' CHECK (length(template_id) <= 80),
    text        text NOT NULL DEFAULT '' CHECK (length(text) <= 1000),
    params      text NOT NULL DEFAULT '' CHECK (length(params) <= 300),
    language    text NOT NULL DEFAULT 'en' CHECK (length(language) <= 10),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (outlet_id, event, channel)
);

-- The send queue and message log. A row is written in the same transaction as the business event (bill paid, day
-- closed...), so a message exists if and only if the event happened, and [dedupe_key] stops it being queued twice.
CREATE TABLE msg_outbox (
    id              bigserial PRIMARY KEY,
    outlet_id       uuid NOT NULL REFERENCES outlets(id),
    dedupe_key      text NOT NULL CHECK (length(dedupe_key) <= 120),
    event           text NOT NULL,
    to_phone        text NOT NULL CHECK (to_phone ~ '^[6-9][0-9]{9}$'),
    vars            text NOT NULL DEFAULT '{}',
    consent         boolean NOT NULL DEFAULT false,
    customer_id     uuid REFERENCES customers(id),
    channel         text NOT NULL DEFAULT '',
    channels_tried  text NOT NULL DEFAULT '',
    status          text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SENDING', 'SENT', 'FAILED', 'EXPIRED', 'SKIPPED')),
    attempts        int NOT NULL DEFAULT 0,
    next_at         timestamptz NOT NULL DEFAULT now(),
    expires_at      timestamptz NOT NULL,
    provider_msg_id text NOT NULL DEFAULT '' CHECK (length(provider_msg_id) <= 80),
    last_error      text NOT NULL DEFAULT '' CHECK (length(last_error) <= 300),
    ref_type        text NOT NULL DEFAULT '',
    ref_id          uuid,
    -- delivery report from the provider (when it sends one): DELIVERED / NOT_DELIVERED / READ
    delivery        text NOT NULL DEFAULT '' CHECK (delivery IN ('', 'DELIVERED', 'NOT_DELIVERED', 'READ')),
    delivered_at    timestamptz,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    sent_at         timestamptz,
    UNIQUE (outlet_id, dedupe_key)
);
CREATE INDEX msg_outbox_due ON msg_outbox (next_at) WHERE status = 'PENDING';
CREATE INDEX msg_outbox_sending ON msg_outbox (updated_at) WHERE status = 'SENDING';
CREATE INDEX msg_outbox_log ON msg_outbox (outlet_id, created_at DESC);
CREATE INDEX msg_outbox_ref ON msg_outbox (ref_id) WHERE ref_id IS NOT NULL;
CREATE INDEX msg_outbox_provider ON msg_outbox (outlet_id, provider_msg_id) WHERE provider_msg_id <> '';

-- Messages the provider sends back to us: delivery reports and "STOP" replies. One secret token per outlet.
CREATE TABLE msg_inbound (
    outlet_id  uuid PRIMARY KEY REFERENCES outlets(id),
    token_hash text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

ALTER TABLE msg_connections ENABLE ROW LEVEL SECURITY; ALTER TABLE msg_connections FORCE ROW LEVEL SECURITY;
ALTER TABLE msg_events ENABLE ROW LEVEL SECURITY;      ALTER TABLE msg_events FORCE ROW LEVEL SECURITY;
ALTER TABLE msg_templates ENABLE ROW LEVEL SECURITY;   ALTER TABLE msg_templates FORCE ROW LEVEL SECURITY;
ALTER TABLE msg_outbox ENABLE ROW LEVEL SECURITY;      ALTER TABLE msg_outbox FORCE ROW LEVEL SECURITY;
ALTER TABLE msg_inbound ENABLE ROW LEVEL SECURITY;     ALTER TABLE msg_inbound FORCE ROW LEVEL SECURITY;
CREATE POLICY msg_connections_all ON msg_connections USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY msg_events_all ON msg_events USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY msg_templates_all ON msg_templates USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY msg_outbox_all ON msg_outbox USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY msg_inbound_all ON msg_inbound USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));

-- Numbers that replied STOP (or were opted out by staff) for the whole business, customer record or not: a bill typed
-- with a walk-in's number must not message someone who said stop.
CREATE TABLE msg_blocked (
    business_id uuid NOT NULL REFERENCES businesses(id),
    phone       text NOT NULL CHECK (phone ~ '^[6-9][0-9]{9}$'),
    source      text NOT NULL DEFAULT '' CHECK (length(source) <= 40),
    created_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (business_id, phone)
);
ALTER TABLE msg_blocked ENABLE ROW LEVEL SECURITY; ALTER TABLE msg_blocked FORCE ROW LEVEL SECURITY;
CREATE POLICY msg_blocked_all ON msg_blocked USING (can_see_business(business_id)) WITH CHECK (can_see_business(business_id));
