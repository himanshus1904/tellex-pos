import { defineConfig } from 'vite'
import preact from '@preact/preset-vite'

// In development the API runs on :8080 and is proxied, so the site and the API share one origin (cookies just work).
// In production VITE_API_URL points at the API (https://api.<domain>), which is on the same site as the website.
export default defineConfig({
  plugins: [preact()],
  server: {
    port: 5173,
    proxy: {
      '/v1': { target: 'http://localhost:8080', changeOrigin: false, ws: true },
    },
  },
  build: { target: 'es2022', sourcemap: false }, // no public source maps
})
