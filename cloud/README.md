# Tellex Cloud

The one cloud Tellex runs for every restaurant. It runs on Kotlin, Ktor (CIO) and PostgreSQL.

It is the system of record for every restaurant. It provides:
- the restaurant website's API (businesses, outlets, menu, staff, devices, reports, settings);
- the POS API for the counter and waiter apps and the web POS, with live updates over `/v1/live`;
- print jobs for the Android counter and the Windows print helper;
- offline bill upload from Android counters;
- Zomato / Swiggy orders through the restaurant's own integrator account;
- SMS / WhatsApp messages through the restaurant's own provider;
- payout reconciliation (the `RECON` add-on);
- the AI Assistant (the `AI` add-on);
- bill links (`/b/<uuid>`).

It compiles the app's pure-Kotlin rules as shared source: `core`, `integrations`, `recon` and `cloudproto` under `app/src/main/java/com/tellex/pos`. So the GST and settlement maths cannot disagree with the device.

## Run

```
./gradlew :cloud:installDist
cloud/build/install/tellex-cloud/bin/tellex-cloud
```

Migrations in `src/main/resources/db/V*.sql` are applied on start, once each, under an advisory lock (safe with several servers).

| Variable | Required | Meaning |
|---|---|---|
| `TELLEX_DB_URL`, `TELLEX_DB_USER`, `TELLEX_DB_PASSWORD` | yes | PostgreSQL, as `jdbc:postgresql://host:5432/db` or the `postgres://user:password@host:5432/db` form that managed hosts hand out (the user and password inside it are used unless the two variables are set). Use a **non-superuser** role without `BYPASSRLS`, so row-level security applies; a `prod` or `staging` server refuses to start otherwise. A table owner is fine, because the tables are `FORCE`d. |
| `TELLEX_PEPPER` | prod | At least 32 random characters. Mixed into OTP and token hashes. |
| `TELLEX_SECRET_KEY` | prod | 32 bytes, base64. Encrypts integrator API secrets at rest. **Losing it means restaurants re-enter their integrator keys.** |
| `TELLEX_ENV` | | `prod` (default). `staging`: a test server on the internet (real keys required; without an SMS provider the sign-in code is shown on screen; the website shows "Test server"; the Test integrator sends pretend online orders). Without an SMS provider it needs `TELLEX_TEST_PHONES` (comma-separated testers' mobiles; Tellex admins are always allowed) and refuses everyone else. **Never use a staging server for real restaurants.** `dev` / `test`: this computer only (a public `TELLEX_PUBLIC_URL` is refused). |
| `TELLEX_PUBLIC_URL` | | Public https address of this API (e.g. `https://api.example.in`), used in webhook and bill links. |
| `TELLEX_WEB_URL` | yes for the website | Address of the website (e.g. `https://app.example.in`). Allowed to call the API with cookies, and used in device-registration links. |
| `TELLEX_WEB_ORIGINS` | | Other website addresses allowed to call the API with cookies, comma separated (e.g. a staging site). `https://` only, plus `http://localhost…` for development. |
| `TELLEX_ADMIN_PHONES` | | Comma-separated mobiles of Tellex staff who see the admin console. |
| `TELLEX_OTP_PROFILE`, `TELLEX_OTP_KEY`, `TELLEX_OTP_SENDER`, `TELLEX_OTP_ENTITY`, `TELLEX_OTP_TEMPLATE_ID`, `TELLEX_OTP_TEXT` | prod | SMS connection for login codes (an `HttpProfile` as JSON) and its DLT template (`{otp}`). |
| `TELLEX_ALERT_TEXT`, `TELLEX_ALERT_TEMPLATE_ID` | | DLT template (`{outlet}`) for "outlet not uploading" owner alerts. |
| `TELLEX_ALERT_<KIND>_TEXT`, `TELLEX_ALERT_<KIND>_TEMPLATE_ID` | | Same for `ORDER_WAITING` and `CHANNEL_FAILED`. |
| `TELLEX_TRUST_PROXY` | | `1` behind a load balancer or Caddy: the client IP comes from `X-Forwarded-For`. The Docker image sets it. |
| `TELLEX_AI_API_KEY` | for AI | Gemini API key (paid tier). Without it the AI Assistant is off everywhere (503 `AI_OFF`). |
| `TELLEX_AI_PROVIDER` | | `gemini` (default). `fake` is a scripted model for demos, allowed only with `TELLEX_ENV=dev`. |
| `TELLEX_AI_MODEL`, `TELLEX_AI_MODEL_FAST` | | Main model (default `gemini-3.8-flash`) and helper model (default `gemini-3.5-flash-lite`). |
| `TELLEX_AI_ENABLED` | | `0` switches the assistant off for everyone (kill switch). |
| `TELLEX_AI_TIMEOUT_SECONDS` | | Longest one answer may take (default 90, 15–300). |
| `TELLEX_AI_BASE_URL` | | Model API address (https only; default Google's). |
| `TELLEX_SUPPORT_WHATSAPP` | | Account Manager WhatsApp number offered in the chat when the assistant cannot help. |
| `TELLEX_TEST_PHONES` | staging | Mobiles allowed to sign in on a test server whose codes are shown on screen. |
| `TELLEX_PROXY_HOPS` | | Proxies in front of the API that add to `X-Forwarded-For` (default 1, Caddy). The client IP is read that many entries from the right, so a client cannot forge it. |
| `TELLEX_DB_POOL` | | Database connections per server (default 16, 4–200). Keep servers × pool below the database's connection limit. |
| `TELLEX_OTP_HOURLY_MAX` | | Sign-in codes sent per hour across everyone (default 3000). A guard against SMS cost abuse; one number gets at most 12 a day. |
| `TELLEX_OUTBOUND_ALLOW_PRIVATE` | | `1` lets restaurant-entered addresses (SMS, integrator) reach private networks. Leave unset in production: calls go only to the public internet over https. |
| `PORT` | | Default 8080. |

Without an alert template, alerts are only logged and audited.

## Deploy (Docker)

The website (`web/`) is hosted on Vercel at `app.<domain>`. This API runs as a Docker container at `api.<domain>`; both on the same domain, so login cookies stay first-party. It cannot run on Vercel: it keeps live connections open and runs background jobs.

```
cp deploy/.env.example deploy/.env      # fill in; never commit it
docker compose -f deploy/docker-compose.yml --env-file deploy/.env up -d --build
```

`deploy/docker-compose.yml` runs the API, PostgreSQL 16, Caddy (automatic HTTPS for `API_DOMAIN`) and the backup service. The API connects as `tellex_app`, a role without bypass rights, so row-level security always applies. With a managed PostgreSQL, delete the `db` service, create the same role there and set `TELLEX_DB_URL` (and use the provider's point-in-time backups as well).

### Backups

The backup service (`deploy/backup.Dockerfile`, `deploy/backup.sh`) runs `pg_dump` daily at `BACKUP_AT`, encrypts the dump with [age](https://age-encryption.org) to `BACKUP_AGE_RECIPIENT`, keeps `BACKUP_KEEP_DAYS` days on the server and copies each file to `BACKUP_REMOTE` with rclone (configured through `RCLONE_CONFIG_OFFSITE_*`). A dump on the same disk is not a backup: set the off-site remote.

- Make the key once on a computer you trust: `age-keygen -o tellex-backup.key` (age 1.4 makes a post-quantum key, `age1pq1…`, which is long; that is expected). Put only the public key in `.env`; `age-keygen -y tellex-backup.key` shows it again at any time. **Never make a second key**: backups made with the first could then not be read. Keep the key file offline (password manager and a printed copy); without it no backup can be read.
- Use a bucket where files cannot be overwritten or deleted for the retention period (object lock), so a stolen server cannot erase the history.
- Without an `age1…` recipient the service refuses to write unencrypted dumps and logs why.
- Test a restore every month with age 1.4.0 or newer: `age -d -i tellex-backup.key FILE.dump.age | pg_restore -d NEW_DB --no-owner`.

Point the `api.` DNS record at the server before the first start, so Caddy can get the certificate. Health check: `GET /healthz` answers `ok`.

The image alone: `docker build -f cloud/Dockerfile -t tellex-cloud .` from the repository root (it builds with `TELLEX_CLOUD_ONLY=1`, which leaves the Android app out of the Gradle build).

## Test server on Render

`render.yaml` describes a test (staging) server: the API as a Docker service and a PostgreSQL 16 database, both in Singapore, which is the closest Render region to India. It needs no domain and no SMS provider.

1. In the Render dashboard choose **New → Blueprint**, pick this repository and fill the values it asks for: `TELLEX_TEST_PHONES` (the testers' mobiles; the server will not start with none), `TELLEX_ADMIN_PHONES`, `TELLEX_WEB_URL` (the website's address) and `TELLEX_PUBLIC_URL` (type any https address for now).
2. After the first deploy, Render shows the service's own `https://….onrender.com` address (it can carry a random suffix). Set `TELLEX_PUBLIC_URL` to it and redeploy.
3. Point the website at it as described in `web/README.md`, "Test server without a domain".

Render generates `TELLEX_PEPPER` and `TELLEX_SECRET_KEY` itself, so they never appear in the repository. Do not delete and re-create the service: a new secret key could not open the integrator keys saved under the old one.
Use a paid instance for the server, never a free one: a free server sleeps when idle, which would stop live screens and background jobs. The database is Render's free one, which holds 1 GB and is **deleted 30 days after it is created** (a 14-day grace period lets you upgrade it): fine for a short test, but for longer testing change its plan to a paid one in the dashboard before it expires. The database is private; to open it from a computer, add that computer's address under the database's **Access Control**.

## Test

The integration tests need a PostgreSQL that the role can drop and recreate the `public` schema in. On a laptop they are skipped when none is reachable; with `TELLEX_TEST_REQUIRE_DB=1` (as in CI) a missing database fails the run instead.

```
export TELLEX_TEST_DB_URL=jdbc:postgresql://localhost:55432/tellex_test   # default
export TELLEX_TEST_DB_USER=tellex TELLEX_TEST_DB_PASSWORD=tellex
./gradlew :cloud:test
```

The app module's `CloudSyncE2ETest` and `OnlineOrderE2ETest` run this server in-process against the same database.

## Payout reconciliation (v2.2)

**Upload.** The owner, manager or accountant uploads the platform's payout file (.xlsx or .csv, at most 20 MB) to `POST /v1/outlets/{id}/payout-files?platform=ZOMATO|SWIGGY&name=…`. The original file is stored unchanged for disputes, de-duplicated by SHA-256.

**Reading the file** (`Sheets.kt`, `Payouts.kt`):
- Columns are found by header name, never by position. This tolerates misspellings, repeated header blocks, error cells and totals rows.
- The reader uses no DTDs or external entities and has hard size limits.

**Checking it.** Orders are matched with the bills the device uploaded:
1. exact order id;
2. id suffix plus amount;
3. same day and amount, marked as a suggestion.

Fees are then checked against the outlet's own rate card, which the restaurant sets in the website (Payouts → Rate card & cycle). Nothing is hard-coded.

**Results.** Issues can be marked raised or resolved, with notes. "Check again" keeps those marks, and the CSV export cannot inject formulas into Excel.

**Not yet confirmed:** Zomato and Swiggy do not publish their file formats. Header aliases must be confirmed against real files from Tellex customers.

## AI Assistant (v2.3)

**Who gets it.** The assistant is an add-on. It is off until Tellex staff add `AI` to an outlet's add-ons in the admin console (Plan & key), where the monthly question allowance is also set (default 300). Usage per outlet for the current month shows in the admin list. Restaurant owners cannot switch it on themselves.

**Where it runs.** Only in the cloud. The owner portal calls `POST /v1/ai/chat`. The tablet calls `POST /v1/device/ai/chat` with its device token, sending the logged-in staff member's name and permissions. Browsers on the restaurant network (LAN dashboard, Windows app) go through the tablet's `POST /api/ai/chat`. Answers stream as `text/event-stream` with these events:
- `start`, `plan`, `tool`, `delta`, `done` / `error`;
- a `ping` heartbeat every 2 s, so a closed chat stops the model within seconds.

**How it answers** (`ai/Agent.kt`). It follows a deep-agent loop over read-only tools that run under the asker's row-level security:
- `sales_summary` uses the same builder as the dashboard;
- `analyze` is whitelisted aggregations only, as parameterised SQL with a 5 s timeout and 200 rows at most;
- `find_bills` and `bill_detail` show customer phones masked to the last 4 digits;
- also `menu_lookup`, `day_status`, `search_help` (articles in `resources/ai/help`), `write_todos`, `read_scratch` (large results) and `delegate` (one level of helper on the fast model).

Limits per question:
- 15 lookups, 3 helpers, 90 s;
- 12 questions a minute per person;
- the outlet's monthly allowance.

Staff without report access get help articles only. Conversations are kept 90 days.

**Provider.** `ai/GeminiProvider.kt` calls the Gemini REST API directly (streaming and function calling). Thought signatures are returned unchanged, and the key is sent in a header, never in the URL. Other providers can be added behind `LlmProvider`.
