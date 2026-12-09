#!/bin/bash
# The API connects as a role that does NOT own bypass rights: row-level security always applies to it.
set -euo pipefail
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<SQL
CREATE ROLE tellex_app LOGIN PASSWORD '${APP_DB_PASSWORD}' NOSUPERUSER NOBYPASSRLS;
GRANT ALL ON SCHEMA public TO tellex_app;
ALTER DATABASE tellex OWNER TO tellex_app;
SQL
