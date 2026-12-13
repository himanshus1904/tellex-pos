// Shared bits for the brochure scripts: points the e2e helpers at the demo stack and logs in without hitting the
// "one sign-in code per 30 seconds" rule (bearer tokens are cached for the demo database).
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
process.env.E2E_API ??= 'http://localhost:8090'
process.env.E2E_BASE ??= 'http://localhost:5180'
const here = path.dirname(fileURLToPath(import.meta.url))
export const lib = await import('../web/e2e/lib.mjs')
export const API = process.env.E2E_API, BASE = process.env.E2E_BASE
const tokFile = path.join(here, '.run', 'tokens.json')
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
export const seed = () => JSON.parse(fs.readFileSync(path.join(here, '.run', 'seed.json'), 'utf8'))

/** A bearer header for [phone], reused from the cache while the server still accepts it. */
export async function login(phone, name = 'Test Owner') {
  let cache = {}; try { cache = JSON.parse(fs.readFileSync(tokFile, 'utf8')) } catch { /* none yet */ }
  if (cache[phone]) {
    const h = { Authorization: 'Bearer ' + cache[phone] }
    if ((await lib.apiCall('GET', '/v1/me', null, h)).status === 200) return h
  }
  for (let i = 0; i < 4; i++) {
    try { const h = await lib.apiLogin(phone, name); cache[phone] = h.Authorization.slice(7); fs.writeFileSync(tokFile, JSON.stringify(cache), { mode: 0o600 }); return h } catch (e) { if (i === 3) throw e; await sleep(31000) }
  }
}
export async function must(method, p, body, headers) {
  await sleep(105)   // the server allows 600 calls a minute per login; stay just under it
  let r = await lib.apiCall(method, p, body, headers)
  for (let i = 0; r.status === 429 && i < 20; i++) { await sleep(3000); r = await lib.apiCall(method, p, body, headers) }   // the server's rate limit: wait and retry
  if (r.status >= 300) throw new Error(`${method} ${p} -> ${r.status} ${r.text.slice(0, 240)}`)
  return r.json ?? {}
}
