# Tellex Cloud

The one cloud Tellex runs for every restaurant. It runs on Kotlin, Ktor (CIO) and PostgreSQL.

It provides:
- the owner portal;
- device sync and restore;
- Zomato / Swiggy orders through the restaurant's own integrator account;
- payout reconciliation (the `RECON` add-on);
- the AI Assistant (the `AI` add-on);
- bill links (`/b/<uuid>`).

**Moving to v3 (cloud-first).** The cloud is becoming the system of record: businesses with outlets, phone-OTP website logins, registered devices (counter, waiter, kitchen, display, print helper) and staff PIN sessions are in place (`Tenancy.kt`, `Devices.kt`, migration V7). Until the POS core moves here (plan phase 2), bills are still made on the main device and uploaded.

It compiles the app's pure-Kotlin rules as shared source: `core`, `integrations`, `recon` and `cloudproto` under `app/src/main/java/com/tellex/pos`. So the GST, settlement maths and sync protocol cannot disagree with the device.

## Run

```
./gradlew :cloud:installDist
cloud/build/install/tellex-cloud/bin/tellex-cloud
```

Migrations in `src/main/resources/db/V*.sql` are applied on start, once each, under an advisory lock (safe with several servers).

| Variable | Required | Meaning |
|---|---|---|
| `TELLEX_DB_URL`, `TELLEX_DB_USER`, `TELLEX_DB_PASSWORD` | yes | PostgreSQL. Use a **non-superuser** role, so row-level security applies. |
| `TELLEX_PEPPER` | prod | At least 32 random characters. Mixed into OTP and token hashes. |
| `TELLEX_SECRET_KEY` | prod | 32 bytes, base64. Encrypts integrator API secrets at rest. **Losing it means restaurants re-enter their integrator keys.** |
| `TELLEX_ENV` | | `prod` (default). `dev` / `test` print OTP codes instead of sending them. |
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
| `PORT` | | Default 8080. |

Without an alert template, alerts are only logged and audited.

## Deploy (Docker)

The website (`web/`) is hosted on Vercel at `app.<domain>`. This API runs as a Docker container at `api.<domain>`; both on the same domain, so login cookies stay first-party. It cannot run on Vercel: it keeps live connections open and runs background jobs.

```
cp deploy/.env.example deploy/.env      # fill in; never commit it
docker compose -f deploy/docker-compose.yml --env-file deploy/.env up -d --build
```

`deploy/docker-compose.yml` runs the API, PostgreSQL 16, Caddy (automatic HTTPS for `API_DOMAIN`) and a nightly `pg_dump` into the `backups` volume. Copy that volume off the server; a dump on the same disk is not a backup. The API connects as `tellex_app`, a role without bypass rights, so row-level security always applies. With a managed PostgreSQL, delete the `db` service, create the same role there and set `TELLEX_DB_URL`.

Point the `api.` DNS record at the server before the first start, so Caddy can get the certificate. Health check: `GET /healthz` answers `ok`.

The image alone: `docker build -f cloud/Dockerfile -t tellex-cloud .` from the repository root (it builds with `TELLEX_CLOUD_ONLY=1`, which leaves the Android app out of the Gradle build).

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

Fees are then checked against the outlet's own rate card, which is synced from the device. Nothing is hard-coded.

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
