import { defineConfig, loadEnv, type Plugin } from 'vite'
import preact from '@preact/preset-vite'

/**
 * Production pages carry a Content-Security-Policy: scripts only from this site, and network calls only to this site
 * and the API (VITE_API_URL, with its wss:// twin for live updates). Even if some text ever slipped into the page as
 * HTML, it could not load a script or send data elsewhere. (frame-ancestors is set as a header in vercel.json.)
 */
function csp(api: string): Plugin {
  const origin = api ? new URL(api).origin : ''
  const connect = ["'self'", origin, origin.replace(/^http/, 'ws')].filter(Boolean).join(' ')
  const policy = [
    "default-src 'self'", "script-src 'self'", "style-src 'self' 'unsafe-inline'", "img-src 'self' data: blob:",
    "font-src 'self'", `connect-src ${connect}`, "media-src 'self' data: blob:", "object-src 'none'", "base-uri 'none'", "form-action 'self'",
  ].join('; ')
  return {
    name: 'tellex-csp',
    apply: 'build',
    transformIndexHtml: (html) => html.replace('<head>', `<head>\n    <meta http-equiv="Content-Security-Policy" content="${policy}" />`),
  }
}

// In development the API runs on :8080 and is proxied, so the site and the API share one origin (cookies just work).
// In production VITE_API_URL points at the API (https://api.<domain>), which is on the same site as the website.
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), 'VITE_')
  return {
    plugins: [preact(), csp((env.VITE_API_URL ?? '').trim())],
    server: {
      port: 5173,
      proxy: {
        '/v1': { target: 'http://localhost:8080', changeOrigin: false, ws: true },
      },
    },
    build: { target: 'es2022', sourcemap: false }, // no public source maps
  }
})
