-- Print jobs. A business event (KOT sent, bill made, day closed ...) writes its document here in the same transaction.
-- The print station for the printer (an Android counter, or the Windows print helper) is pinged, claims the job with
-- a short lease, prints it and reports back. The sender's screen shows the status, and warns when nobody picks it up.

CREATE TABLE print_jobs (
    id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    outlet_id         uuid NOT NULL REFERENCES outlets(id),
    kind              text NOT NULL CHECK (kind IN ('KOT', 'CANCEL', 'BILL', 'RECEIPT', 'VOUCHER', 'REPORT', 'TEST')),
    ref_id            uuid,                                                   -- the KOT / bill / receipt / voucher / day
    title             text NOT NULL CHECK (length(title) <= 80),
    printer_id        uuid REFERENCES printers(id),
    station_device_id uuid REFERENCES devices(id),
    copies            int  NOT NULL DEFAULT 1 CHECK (copies BETWEEN 1 AND 5),
    open_drawer       boolean NOT NULL DEFAULT false,
    doc               jsonb NOT NULL,                                         -- the document as it was at the event
    status            text NOT NULL DEFAULT 'WAITING' CHECK (status IN ('WAITING', 'PRINTING', 'PRINTED', 'FAILED', 'NO_PRINTER', 'CANCELLED')),
    attempts          int  NOT NULL DEFAULT 0,
    lease_until       timestamptz,
    error             text NOT NULL DEFAULT '' CHECK (length(error) <= 200),
    created_by        uuid REFERENCES staff(id),
    created_at        timestamptz NOT NULL DEFAULT now(),
    printed_at        timestamptz
);
CREATE INDEX print_jobs_station ON print_jobs (station_device_id, created_at) WHERE status IN ('WAITING', 'PRINTING');
CREATE INDEX print_jobs_ref ON print_jobs (ref_id);
CREATE INDEX print_jobs_outlet ON print_jobs (outlet_id, created_at);

ALTER TABLE print_jobs ENABLE ROW LEVEL SECURITY;
ALTER TABLE print_jobs FORCE ROW LEVEL SECURITY;
CREATE POLICY print_jobs_all ON print_jobs USING (can_see_outlet(outlet_id)) WITH CHECK (can_see_outlet(outlet_id));

-- when the device last talked to the cloud (print stations: when they last asked for jobs)
ALTER TABLE devices ADD COLUMN IF NOT EXISTS station_seen_at timestamptz;
