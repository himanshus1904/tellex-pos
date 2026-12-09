-- v2.0 additions: public bill links and alert bookkeeping.

-- bill pages are found by the bill's random uuid (unguessable), across all outlets
CREATE INDEX sync_rows_bill_uuid_idx ON sync_rows ((data->>'uuid')) WHERE tbl = 'bills';

CREATE TABLE alerts_sent (
    outlet_id  uuid NOT NULL REFERENCES outlets(id),
    kind       text NOT NULL,
    sent_at    timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (outlet_id, kind)
);
