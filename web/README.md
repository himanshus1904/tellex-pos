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
