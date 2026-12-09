-- v2.3: AI Assistant (add-on "AI", off by default). Conversations are kept 90 days.

ALTER TABLE outlets ADD COLUMN ai_monthly_cap int NOT NULL DEFAULT 300;

CREATE TABLE ai_conversations (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id   uuid NOT NULL REFERENCES outlets(id),         -- the outlet whose allowance is used
    owner       text NOT NULL,                                -- 'acct:<account id>' (portal) or 'dev:<device id>' (tablet)
    title       text NOT NULL DEFAULT '',
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ai_conv_owner_idx ON ai_conversations (owner, updated_at DESC);
CREATE INDEX ai_conv_age_idx ON ai_conversations (updated_at);

CREATE TABLE ai_messages (
    id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    conversation_id  uuid NOT NULL REFERENCES ai_conversations(id) ON DELETE CASCADE,
    outlet_id        uuid NOT NULL REFERENCES outlets(id),
    role             text NOT NULL CHECK (role IN ('user', 'assistant')),
    text             text NOT NULL,
    trace            jsonb NOT NULL DEFAULT '[]'::jsonb,       -- tool names, short args, ok, ms (no results)
    tokens_in        int NOT NULL DEFAULT 0,
    tokens_out       int NOT NULL DEFAULT 0,
    error            text NOT NULL DEFAULT '',
    rating           smallint CHECK (rating IN (-1, 1)),
    created_at       timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ai_msg_conv_idx ON ai_messages (conversation_id, created_at);

CREATE TABLE ai_usage (
    outlet_id   uuid NOT NULL REFERENCES outlets(id),
    month       date NOT NULL,                                -- first day of the month (IST)
    messages    int NOT NULL DEFAULT 0,
    tokens_in   bigint NOT NULL DEFAULT 0,
    tokens_out  bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (outlet_id, month)
);

ALTER TABLE ai_conversations ENABLE ROW LEVEL SECURITY;  ALTER TABLE ai_conversations FORCE ROW LEVEL SECURITY;
ALTER TABLE ai_messages ENABLE ROW LEVEL SECURITY;       ALTER TABLE ai_messages FORCE ROW LEVEL SECURITY;
ALTER TABLE ai_usage ENABLE ROW LEVEL SECURITY;          ALTER TABLE ai_usage FORCE ROW LEVEL SECURITY;
CREATE POLICY ai_conv_all ON ai_conversations USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY ai_msg_all ON ai_messages USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
CREATE POLICY ai_usage_all ON ai_usage USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));
