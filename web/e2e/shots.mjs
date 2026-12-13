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

  // the Tellex admin console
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
  const pos = await device(seed.codes.counter, 'counter')
  await waitText(pos, 'Who is working?'); await shoot(pos, 'pos-who', { full: false })
  const signInCashier = async () => { await click(pos, seed.pin.cashier[0]); for (const d of seed.pin.cashier[1]) await click(pos, d, { exact: true }) }
  await signInCashier()
  await shoot(pos, 'pos-pin', { full: false })
  // resizing sends this screen back to "Who is working?": pick the cashier and type the PIN again
  if (!(await pos.$$eval('button', (b) => b.some((x) => x.textContent.trim() === 'OK')))) await signInCashier()
  await click(pos, 'OK', { exact: true }); await waitText(pos, 'Tables')
  await shoot(pos, 'pos-tables', { full: false })
  await clickTest(pos, 'table', 0); await pos.waitForSelector('[data-testid="menu-item"]'); await shoot(pos, 'pos-order', { full: false })
  const kitchen = await device(seed.codes.kitchen, 'kitchen'); await sleep(1500); await shoot(kitchen, 'kitchen', { full: false })
  const display = await device(seed.codes.display, 'display'); await sleep(1500); await shoot(display, 'display', { full: false })
} finally {
  console.log(`${count} screenshots in ${SHOT_DIR}${label}/`)
  if (problems.length) console.log('console errors / failed calls while capturing:\n' + [...new Set(problems)].slice(0, 20).join('\n'))
  await browser.close()
}
