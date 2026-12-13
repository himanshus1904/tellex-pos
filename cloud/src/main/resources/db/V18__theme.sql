-- The restaurant's own colour. One primary colour picked by the owner on the website; the server derives every
-- shade from it (see Theme.kt). NULL means the DineX default. Only an exact #RRGGBB is ever stored, so what is
-- later written into a stylesheet or sent to a device is always a plain hex colour.
ALTER TABLE businesses ADD COLUMN theme_primary    text CHECK (theme_primary IS NULL OR theme_primary ~ '^#[0-9A-F]{6}$');
ALTER TABLE businesses ADD COLUMN theme_updated_at timestamptz;
