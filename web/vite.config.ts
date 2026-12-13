import { defineConfig, loadEnv, type Plugin } from 'vite'
import preact from '@preact/preset-vite'

/**
 * Production pages carry a Content-Security-Policy: scripts only from this site, and network calls only to this site
 * and the API (VITE_API_URL, and VITE_LIVE_URL when live updates go straight to the API; each with its wss:// twin). Even if some text ever slipped into the page as
 * HTML, it could not load a script or send data elsewhere. (frame-ancestors is set as a header in vercel.json.)
 */
function csp(...addresses: string[]): Plugin {
  const origins = [...new Set(addresses.filter(Boolean).map((a) => new URL(a).origin))]
  const connect = ["'self'", ...origins.flatMap((o) => [o, o.replace(/^http/, 'ws')])].join(' ')
  const policy = [
    "default-src 'self'", "script-src 'self'", "style-src 'self' 'unsafe-inline'", "img-src 'self' data: blob:",
    "font-src 'self'", `connect-src ${connect}`, "media-src 'self' data: blob:", "object-src 'none'", "base-uri 'none'", "form-action 'self'",
  ].join('; ')
  return {
    name: 'dinex-csp',
    apply: 'build',
    transformIndexHtml: (html) => html.replace('<head>', `<head>\n    <meta http-equiv="Content-Security-Policy" content="${policy}" />`),
  }
}

// In development the API runs on :8080 (or DINEX_DEV_API) and is proxied, so the site and the API share one origin (cookies just work).
// In production VITE_API_URL points at the API (https://api.<domain>), which is on the same site as the website.
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), 'VITE_')
  return {
    plugins: [preact(), csp((env.VITE_API_URL ?? '').trim(), (env.VITE_LIVE_URL ?? '').trim())],
    server: {
      port: 5173,
      proxy: {
        '/v1': { target: process.env.DINEX_DEV_API ?? 'http://localhost:8080', changeOrigin: false, ws: true },
      },
    },
    build: { target: 'es2022', sourcemap: false }, // no public source maps
  }
})
