-- Phase 6: the cloud is the system of record. The tablet-era copy of device rows (sync_rows), the device upload
-- cursors and the config change queue are no longer written or read by anything.
DROP TABLE IF EXISTS sync_rows;
DROP TABLE IF EXISTS sync_cursors;
DROP TABLE IF EXISTS config_changes;

-- The Windows print helper reports the printers installed on its computer, so the website can offer them by name.
ALTER TABLE devices ADD COLUMN local_printers jsonb NOT NULL DEFAULT '[]';
