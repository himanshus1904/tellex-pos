-- Phase 6: a Zomato / Swiggy order becomes a POS order in the cloud the moment it is accepted.

-- Order history: row-level security on the event's own outlet (V7's policy went through a join on every row).
ALTER TABLE agg_events ADD COLUMN outlet_id uuid REFERENCES outlets(id);
UPDATE agg_events e SET outlet_id = o.outlet_id FROM agg_orders o WHERE o.id = e.order_id;
ALTER TABLE agg_events ALTER COLUMN outlet_id SET NOT NULL;
-- the request id a counter sent with an action: a repeated tap (or a retry after a network drop) is answered once
ALTER TABLE agg_events ADD COLUMN request_id text NOT NULL DEFAULT '' CHECK (length(request_id) <= 80);
CREATE UNIQUE INDEX agg_events_request ON agg_events (outlet_id, request_id) WHERE request_id <> '';
DROP POLICY agg_events_all ON agg_events;
CREATE POLICY agg_events_all ON agg_events USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));

-- What staff must look at: items not on the menu, a cancellation after billing, a bill that could not be made.
ALTER TABLE agg_orders ADD COLUMN issue text NOT NULL DEFAULT '' CHECK (length(issue) <= 300);
CREATE INDEX agg_orders_time ON agg_orders (outlet_id, received_at);

-- Per platform: whether the store is taking orders (as last asked), and when the menu was last sent.
ALTER TABLE outlet_channels
    ADD COLUMN store_open jsonb NOT NULL DEFAULT '{}',
    ADD COLUMN menu_pushed_at timestamptz,
    ADD COLUMN checked_at timestamptz;
ALTER TABLE agg_outbox ADD COLUMN actor text NOT NULL DEFAULT '';
CREATE INDEX agg_outbox_outlet ON agg_outbox (outlet_id, id);

-- An online order can be billed by Tellex itself (food handed to the rider, or auto-accepted): no staff member then.
ALTER TABLE bills ALTER COLUMN created_by DROP NOT NULL,
    ADD CONSTRAINT bills_who CHECK (created_by IS NOT NULL OR order_type IN ('SWIGGY', 'ZOMATO', 'DELIVERY'));
ALTER TABLE payments ALTER COLUMN created_by DROP NOT NULL,
    ADD CONSTRAINT payments_who CHECK (created_by IS NOT NULL OR mode = 'ONLINE');
COMMENT ON COLUMN bills.created_by IS 'null: billed by Tellex for an online order (marked ready, or picked up by the rider)';
