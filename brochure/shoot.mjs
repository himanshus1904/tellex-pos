// Takes the brochure's screenshots on the demo stack. Run all, or only named ones:
//   node brochure/shoot.mjs               every shot
//   node brochure/shoot.mjs overview bills    only these
// Shots land in brochure/shots/<name>.jpg (viewport only, 1440x900 at 1.5x). Each shot waits for the page to be live and
// hides the "Test server" tag, so the brochure shows the product the way a customer sees it.
import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { BASE, lib, seed } from './demo.mjs'
const { launch, signIn, click, fill, sleep, text, waitText, watch, problems, PHONES, ADMINS } = lib
const here = path.dirname(fileURLToPath(import.meta.url))
const OUT = path.join(here, 'shots'), RUN = path.join(here, '.run')
fs.mkdirSync(OUT, { recursive: true })
const SCALE = 1.5

export const shots = {}                 // name -> async (ctx) => void ; ctx.p is the page
export const def = (name, fn) => { shots[name] = fn }

const browser = await launch()
const S = seed()
const cookieFile = path.join(RUN, 'cookies-owner.json')
let ownerCtx = null

async function page(ctx, { w = 1440, h = 900, mobile = false, hideBanner = false } = {}) {
  const p = await ctx.newPage()
  await p.setViewport({ width: w, height: h, deviceScaleFactor: mobile ? 2 : SCALE, isMobile: mobile, hasTouch: mobile })
  await p.evaluateOnNewDocument(() => { const add = () => { const s = document.createElement('style'); s.textContent = '.test-server{display:none!important}'; document.head.append(s) }; if (document.head) add(); else document.addEventListener('DOMContentLoaded', add) })
  if (hideBanner) {
    await p.setRequestInterception(true)
    p.on('request', (r) => r.url().endsWith('/v1/server') ? r.respond({ status: 200, contentType: 'application/json', body: JSON.stringify({ testServer: false, codeOnScreen: true }) }) : r.continue())
  }
  return watch(p, 'shoot')
}
/** A page signed in as the restaurant owner (signs in once, then reuses the cookies). */
async function owner(opts = {}) {
  if (!ownerCtx) {
    ownerCtx = await browser.createBrowserContext()
    const p = await page(ownerCtx)
    await p.goto(BASE + '/', { waitUntil: 'networkidle0' })
    if (fs.existsSync(cookieFile)) await p.setCookie(...JSON.parse(fs.readFileSync(cookieFile, 'utf8')))
    await p.goto(`${BASE}/o/${S.outlet}/overview`, { waitUntil: 'networkidle0' })
    if (new URL(p.url()).pathname.startsWith('/login')) {
      await signIn(p, PHONES.shots, 'Asha Verma')
      fs.writeFileSync(cookieFile, JSON.stringify(await p.cookies()), { mode: 0o600 })
    }
    await p.close()
  }
  return page(ownerCtx, opts)
}
async function live(p) { await p.waitForFunction(() => { const l = document.querySelector('.live-pill'); return !l || !l.classList.contains('off') }, { timeout: 15000 }).catch(() => {}) }
/** The demo has no real tablets ringing in, so mark its devices as just seen (green dots) and its print jobs as printed (no printer is attached). */
export function fresh() {
  spawnSync('/opt/homebrew/opt/postgresql@16/bin/psql', ['-h', 'localhost', '-p', '55432', '-U', 'postgres', '-d', 'tellex_demo', '-At', '-c',
    `UPDATE devices SET last_seen = now() WHERE revoked_at IS NULL;
     UPDATE devices SET station_seen_at = now() WHERE id IN (SELECT station_device_id FROM printers WHERE station_device_id IS NOT NULL);
     UPDATE print_jobs SET status='PRINTED', error='', printed_at = created_at, lease_until = NULL WHERE status IN ('NO_PRINTER','WAITING','FAILED','PRINTING')`],
    { encoding: 'utf8', env: { ...process.env, PGPASSWORD: 'postgres' } })
}
/** Tickets from before this session are long since eaten: the kitchen screen starts with only the live ones. */
export function servePast(keepOrder) {
  spawnSync('/opt/homebrew/opt/postgresql@16/bin/psql', ['-h', 'localhost', '-p', '55432', '-U', 'postgres', '-d', 'tellex_demo', '-At', '-c',
    `UPDATE kots SET kitchen_status = 'SERVED' WHERE kitchen_status <> 'SERVED' AND created_at < now() - interval '30 minutes'` + (keepOrder ? ` OR (kitchen_status <> 'SERVED' AND order_id <> '${keepOrder}' AND created_at < now() - interval '3 hours')` : '')],
    { encoding: 'utf8', env: { ...process.env, PGPASSWORD: 'postgres' } })
}
export async function go(p, url) { fresh(); await p.goto(BASE + url, { waitUntil: 'networkidle0' }); await live(p); await sleep(900) }
export async function snap(p, name, { clip, full = false } = {}) {
  await sleep(300)
  await p.screenshot({ path: path.join(OUT, name + '.jpg'), type: 'jpeg', quality: 82, fullPage: full, ...(clip ? { clip } : {}) })
  console.log('  shot', name)
}
export const ctxApi = { owner, page, browser, S, go, snap, click, fill, sleep, text, waitText, fresh, servePast }

// ---- plain console pages (more elaborate ones are added by name below)
const O = (k) => `/o/${S.outlet}/${k}`
const PLAIN = ['overview', 'bills', 'day', 'dashboard', 'reports', 'menu', 'floor', 'kitchens', 'staff', 'devices', 'team', 'customers', 'expenses', 'stock', 'payouts', 'online', 'messages', 'start', 'profile', 'colours', 'settings']
// pages whose default view is "today" are shot over a week or a month, so the lists and charts show a restaurant that has been trading
const AFTER = {
  bills: async (p) => { await click(p, 'Last 7 days'); await sleep(1200) },
  reports: async (p) => { await p.select('select[aria-label="Dates"]', '30d'); await sleep(1500) },
}
for (const k of PLAIN) {
  def(k, async () => { const p = await owner(); await go(p, O(k)); await AFTER[k]?.(p); await snap(p, k); await p.close() })
}
await import('./shots-extra.mjs').then((m) => m.register?.(ctxApi, def)).catch((e) => { if (e.code !== 'ERR_MODULE_NOT_FOUND') throw e })

const want = process.argv.slice(2)
const keepFresh = setInterval(fresh, 1000)      // a printer is attached and the tablets are on: green dots, nothing stuck in the print queue
try {
  for (const name of want.length ? want : Object.keys(shots)) {
    if (!shots[name]) { console.log('unknown shot', name); continue }
    try { await shots[name]() } catch (e) { console.log('  FAILED', name, '-', e.message.split('\n')[0]) }
  }
} finally {
  if (problems.length) console.log('console errors / failed calls:\n' + [...new Set(problems)].slice(0, 12).join('\n'))
  clearInterval(keepFresh)
  await browser.close()
}
