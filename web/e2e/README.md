# Browser tests (end to end)

These drive a real Chrome through the website against a real (local, throwaway) test server. They are the safety net for restyling and renaming: a screen can change how it looks, but these flows must keep passing.

```
npm run e2e                          # all flows
npm run e2e -- online-test           # one flow (flows/<name>.mjs)
npm run e2e:shots -- before          # screenshots of every page at 1440 / 1024 / 390 px into e2e/shots/before/
```

What it needs: Chrome (set `CHROME_PATH` if it is not in the usual place), the local Postgres on port 55432 (see `cloud/README.md`), and `npm install` in `web/`.

What `npm run e2e` does: resets the database `tellex_e2e`, builds the server (`:cloud:installDist`), starts it as a test server (`TELLEX_ENV=staging`, sign-in code shown on screen for the listed test numbers), starts the website (live updates straight to the server, like the no-domain setup), runs the flows, and stops everything. Server and website logs are in `e2e/server.log` and `e2e/web.log`.

Test an already-running stack instead: `E2E_EXTERNAL=1 E2E_BASE=https://... E2E_API=https://...` (the numbers in `lib.mjs` must be allowed testers there).

## Flows

| Flow | What it proves |
|---|---|
| `counter-kitchen` | sign in, set up a restaurant, register a browser counter and a kitchen screen, take an order, the kitchen sees it live, bill and pay, the back office shows it |
| `online-test` | the no-domain test server: sign-in through the website address, the admin switches on online orders, the Test integrator, a pretend order shows on a second screen live, the cancel too |
| `payout-upload` | a small payout file is uploaded and listed |

A flow fails on a failed step, **and** on any browser console error or failed `/v1/` call.

## Rules for writing or changing a flow

- Find things by what a person sees: button text, field label, `aria-label`, role (`[role=dialog]`), or a `data-testid`. **Never** by a CSS class, and never by the product name (it is being renamed).
- Add a `data-testid` to anything that has no stable visible name (`table`, `menu-item`, `device-code`, `otp-code`, ...).
- One restaurant per flow, with the fixed test numbers in `lib.mjs`. The sign-in code can be asked for once every 30 seconds per number, so a flow that needs an admin uses its own number in `ADMINS`.
- Screenshots (`shots/`) are not committed: recreate the "before" set from the git tag `pre-redesign`.
