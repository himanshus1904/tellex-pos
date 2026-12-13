// Screenshots of every page at three widths, into e2e/shots/<label>/<width>/<page>.png, for before/after comparisons.
// Usage: npm run e2e:shots -- <label>   (default label: "current")
import fs from 'node:fs'
import { ADMINS, BASE, PHONES, SHOT_DIR, click, clickTest, launch, signIn, sleep, waitText, watch, problems } from './lib.mjs'
import { seedShowcase } from './seed.mjs'

const label = process.argv[2] || 'current'
const WIDTHS = [[1440, 900, false], [1024, 768, false], [390, 844, true]]
const out = (w, name) => { const d = `${SHOT_DIR}${label}/${w}/`; fs.mkdirSync(d, { recursive: true }); return `${d}${name}.png` }
let count = 0
/** Takes [name] at every width on the same page (so a screen keeps its state). */
async function shoot(page, name, { full = true, settle = 700 } = {}) {
  for (const [w, h, mobile] of WIDTHS) {
    await page.setViewport({ width: w, height: h, isMobile: mobile, hasTouch: mobile, deviceScaleFactor: 1 })
    await sleep(settle)
    await page.screenshot({ path: out(w, name), fullPage: full }); count++
  }
  await page.setViewport({ width: 1440, height: 900 }); await sleep(300)  // back to desktop, so a screen carries on as before
}
async function open(page, url, name, opts) {
  await page.setViewport({ width: 1440, height: 900 })
  await page.goto(BASE + url, { waitUntil: 'networkidle0' }); await sleep(500)
  await shoot(page, name, opts)
}

const browser = await launch()
try {
  console.log('seeding a demo restaurant...')
  const seed = await seedShowcase(); const oid = seed.outlet

  // signed out
  const anon = watch(await (await browser.createBrowserContext()).newPage(), 'anon')
  await open(anon, '/login', 'login')
  await anon.type('input[type=tel]', PHONES.setup); await click(anon, 'Send code'); await anon.waitForSelector('[data-testid="otp-code"], input[autocomplete="one-time-code"]', { timeout: 40000 }); await shoot(anon, 'login-code')
  await open(anon, '/signup', 'signup')

  // the restaurant console
  const owner = watch(await (await browser.createBrowserContext()).newPage(), 'owner')
  await signIn(owner, PHONES.shots)
  const pages = ['overview', 'bills', 'day', 'dashboard', 'reports', 'ai', 'menu', 'floor', 'kitchens', 'staff', 'devices', 'team', 'customers', 'expenses', 'stock', 'payouts', 'online', 'messages', 'start', 'profile', 'settings']
  for (const k of pages) await open(owner, `/o/${oid}/${k}`, 'console-' + k)

  // the DineX admin console
  const admin = watch(await (await browser.createBrowserContext()).newPage(), 'admin')
  await signIn(admin, ADMINS.shots, 'Admin')
  for (const k of ['businesses', 'signups', 'admins', 'settings']) await open(admin, `/admin/${k}`, 'admin-' + k)

  // the browser counter, kitchen screen and order-ready display
  const device = async (code, name) => {
    const p = watch(await (await browser.createBrowserContext()).newPage(), name)
    await p.setViewport({ width: 1440, height: 900 })
    await p.goto(`${BASE}/pos/register?code=${code}`, { waitUntil: 'networkidle0' }); await click(p, 'Set up'); await sleep(800)
    return p
  }
  // Switching to a phone viewport makes Puppeteer reload the page, and a reload drops the cashier's sign-in, so the counter
  // is not resized in place: the device is registered once, then each width gets a fresh page opened at that size.
  const posCtx = await browser.createBrowserContext()
  const reg = watch(await posCtx.newPage(), 'counter')
  await reg.setViewport({ width: 1440, height: 900 })
  await reg.goto(`${BASE}/pos/register?code=${seed.codes.counter}`, { waitUntil: 'networkidle0' }); await click(reg, 'Set up'); await waitText(reg, 'Who is working?'); await reg.close()
  for (const [w, h, mobile] of WIDTHS) {
    const pos = watch(await posCtx.newPage(), 'counter-' + w)
    await pos.setViewport({ width: w, height: h, isMobile: mobile, hasTouch: mobile, deviceScaleFactor: 1 })
    await pos.goto(`${BASE}/pos`, { waitUntil: 'networkidle0' })
    const shot = async (name) => { await sleep(700); await pos.screenshot({ path: out(w, name) }); count++ }
    await waitText(pos, 'Who is working?'); await shot('pos-who')
    await click(pos, seed.pin.cashier[0]); await shot('pos-pin')
    for (const d of seed.pin.cashier[1]) await click(pos, d, { exact: true })
    await click(pos, 'OK', { exact: true }); await waitText(pos, 'Tables'); await shot('pos-tables')
    await clickTest(pos, 'table', 0); await pos.waitForSelector('[data-testid="menu-item"]'); await shot('pos-order')
    await click(pos, 'Lock'); await waitText(pos, 'Who is working?')  // so the next width starts signed out
    await pos.close()
  }
  const kitchen = await device(seed.codes.kitchen, 'kitchen'); await sleep(1500); await shoot(kitchen, 'kitchen', { full: false })
  const display = await device(seed.codes.display, 'display'); await sleep(1500); await shoot(display, 'display', { full: false })
} finally {
  console.log(`${count} screenshots in ${SHOT_DIR}${label}/`)
  if (problems.length) console.log('console errors / failed calls while capturing:\n' + [...new Set(problems)].slice(0, 20).join('\n'))
  await browser.close()
}
