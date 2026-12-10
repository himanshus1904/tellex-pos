# Tellex website

The website for restaurant admins, Tellex admins, the browser counter (`/pos`), the kitchen screen (`/kitchen`) and the order display (`/display`).
Built with TypeScript, Vite and Preact.

## Run locally
1. Start the API on port 8080 (see `cloud/`).
2. Run these commands:
   ```
   npm ci
   npm run dev        # http://localhost:5173. Vite forwards /v1 (including the live socket) to :8080.
   ```

Checks (CI runs the same):
```
npm run typecheck && npm test && npm run build
```

## Deploy on Vercel
1. In Vercel, choose **Add New → Project**, import this GitHub repo and set **Root Directory** to `web`.
   Vercel then reads `vercel.json` for the build, the page routes and the security headers.
2. Under **Environment variables**, set `VITE_API_URL` to the API address, for example `https://api.<your-domain>`.
   The website and the API must be on the **same site**, for example `app.<your-domain>` and `api.<your-domain>`. If they are not, sign-in cookies are blocked.
   A `*.vercel.app` address works only for preview builds that do not sign in.
3. Add the custom domain `app.<your-domain>` in Vercel.
4. On the API server, set:
   - `TELLEX_WEB_URL=https://app.<your-domain>`, which allows the website to call the API with cookies;
   - `TELLEX_PUBLIC_URL`.

## Test server without a domain

Until there is a domain, the website can run on its free `*.vercel.app` address against a **test server** (an API started with `TELLEX_ENV=staging`). The website then:
- sends its API calls to its own address, and Vercel passes them on to the API. The sign-in cookie therefore belongs to the website's own address and works;
- opens live updates straight to the API with a one-use 30-second pass (`POST /v1/live/ticket`), because Vercel cannot pass on live connections.

Steps, once the API has an address (for example `https://tellex-api.example.app`):
1. In `web/vercel.json`, add this rewrite as the **first** entry of `rewrites`, before the page rule:
   `{ "source": "/v1/:path*", "destination": "https://tellex-api.example.app/v1/:path*" }`
2. In Vercel's environment variables:
   - leave `VITE_API_URL` **empty**, so calls go to the website's own address;
   - set `VITE_LIVE_URL` to the API address.

   Then redeploy.
3. On the API, set:
   - `TELLEX_ENV=staging`;
   - `TELLEX_TEST_PHONES` to the testers' mobile numbers (only they, and Tellex admins, can sign in);
   - `TELLEX_WEB_URL` to the Vercel address;
   - `TELLEX_PUBLIC_URL` to the API address;
   - real `TELLEX_PEPPER` and `TELLEX_SECRET_KEY`.

What a test server does differently:
- Without an SMS provider, the sign-in code is shown on screen.
- Every page shows a "Test server" label.
- **Zomato & Swiggy → Connection** offers the *Test integrator*, which can send pretend Zomato/Swiggy orders and play the rider or the customer. Test orders are kept out of payout checks.

Never use a test server for real restaurants: sign-in codes are shown on screen, so anyone who knows a tester's number could sign in as them. When the domain is ready:
1. Remove the rewrite and `VITE_LIVE_URL`.
2. Set `VITE_API_URL` to `https://api.<your-domain>`.
3. Set `TELLEX_ENV=prod` with an SMS provider.
