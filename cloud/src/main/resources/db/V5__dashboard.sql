-- v2.3: indexes for the owner-portal dashboard (live floor, cancel log, cash drawer).
CREATE INDEX IF NOT EXISTS sync_rows_items_order_idx ON sync_rows (outlet_id, (data->>'orderId')) WHERE tbl = 'order_items';
CREATE INDEX IF NOT EXISTS sync_rows_items_cancel_idx ON sync_rows (outlet_id, ((data->>'cancelledAt')::bigint)) WHERE tbl = 'order_items' AND data->>'status' = 'CANCELLED';
CREATE INDEX IF NOT EXISTS sync_rows_orders_status_idx ON sync_rows (outlet_id, (data->>'status')) WHERE tbl = 'orders';
CREATE INDEX IF NOT EXISTS sync_rows_ledger_date_idx ON sync_rows (outlet_id, ((data->>'date')::bigint)) WHERE tbl = 'ledger_entries';
