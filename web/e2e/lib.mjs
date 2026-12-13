// Shared helpers for the browser tests (puppeteer-core driving the system Chrome).
// Rules that keep these tests stable while screens are restyled or renamed:
//  - find things by what a person sees or a screen reader announces (button text, field label, aria-label, role),
//    or by a data-testid; never by a CSS class or by the product name.
import puppeteer from 'puppeteer-core'
import fs from 'node:fs'
import os from 'node:os'

export const BASE = process.env.E2E_BASE || 'http://localhost:5173'
export const API = process.env.E2E_API || 'http://localhost:8080'
export const SHOT_DIR = process.env.E2E_SHOTS || new URL('./shots/', import.meta.url).pathname

/** Fixed test numbers: the local test server lists them as testers (see run.mjs). */
export const PHONES = { counter: '9800000001', online: '9800000002', payout: '9800000003', shots: '9800000004', setup: '9800000005', colours: '9800000006' }
/** Admin numbers (one per flow: the sign-in code can be asked for once every 30 seconds per number). */
export const ADMINS = { online: '9000000001', payout: '9000000002', shots: '9000000003' }

const CHROME = [process.env.CHROME_PATH, '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', '/usr/bin/google-chrome', '/usr/bin/chromium']
  .find((p) => p && fs.existsSync(p))

export async function launch(extra = {}) {
  if (!CHROME) throw new Error('Chrome not found: set CHROME_PATH')
  return puppeteer.launch({
    executablePath: CHROME, headless: true, userDataDir: fs.mkdtempSync(os.tmpdir() + '/e2e-chrome-'),
    args: ['--no-first-run', '--no-default-browser-check'], defaultViewport: { width: 1366, height: 900 }, ...extra,
  })
}

export const problems = []
const IGNORED = [/favicon/i]
/** Records console errors, page errors and failed API calls so a run can fail on them. */
export function watch(page, name) {
  page.on('console', (m) => { if (m.type() === 'error' && !IGNORED.some((r) => r.test(m.text()))) problems.push(`[${name}] console.error: ${m.text()}`) })
  page.on('pageerror', (e) => problems.push(`[${name}] pageerror: ${e.message}`))
  page.on('response', (r) => {
    const u = r.url()
    if (u.includes('/v1/') && r.status() >= 400) problems.push(`[${name}] HTTP ${r.status()} ${r.request().method()} ${u.replace(BASE, '').replace(API, '')}`)
  })
  return page
}

export const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

let shot = 0
export async function snap(page, label, dir = '') {
  const d = SHOT_DIR + dir + (dir && !dir.endsWith('/') ? '/' : '')
  fs.mkdirSync(d, { recursive: true })
  const f = `${d}${String(++shot).padStart(3, '0')}-${label}.png`
  await page.screenshot({ path: f, fullPage: false })
  return f
}

/** Clicks the last visible button, link or tab whose text (or aria-label) contains [text]; the last one is the top-most (a dialog). */
export async function click(page, text, { exact = false, within = 'body', timeout = 8000 } = {}) {
  const end = Date.now() + timeout
  while (Date.now() < end) {
    const ok = await page.evaluate((text, exact, within) => {
      const root = document.querySelector(within) ?? document.body
      const els = [...root.querySelectorAll('button, a, [role=tab], [role=button], [role=menuitem]')].filter((e) => {
        const t = (e.textContent ?? '').replace(/\s+/g, ' ').trim() || e.getAttribute('aria-label') || ''
        const r = e.getBoundingClientRect()
        return (exact ? t === text : t.includes(text)) && r.width > 0 && r.height > 0 && !e.disabled
      })
      const el = els.at(-1)
      if (!el) return false
      el.scrollIntoView({ block: 'center' })
      el.click()
      return true
    }, text, exact, within)
    if (ok) { await sleep(250); return }
    await sleep(150)
  }
  throw new Error(`no clickable "${text}"`)
}

/** Clicks the [n]th visible element with data-testid [id]. */
export async function clickTest(page, id, n = 0, timeout = 8000) {
  await page.waitForSelector(`[data-testid="${id}"]`, { timeout, visible: true })
  const els = await page.$$(`[data-testid="${id}"]`)
  if (!els[n]) throw new Error(`no [data-testid=${id}] number ${n}`)
  await els[n].evaluate((e) => e.click()); await sleep(250)
}

/** Types into the input, select or textarea whose visible label (or aria-label) starts with [label]. */
export async function fill(page, label, value, { timeout = 8000 } = {}) {
  const end = Date.now() + timeout
  while (Date.now() < end) {
    const handle = await page.evaluateHandle((label) => {
      const vis = (e) => { const r = e.getBoundingClientRect(); return r.width > 0 && r.height > 0 }
      const byLabel = [...document.querySelectorAll('label, .field')].filter((f) => {
        const s = f.querySelector(':scope > span') ?? f
        return vis(f) && (s.textContent ?? '').trim().startsWith(label) && f.querySelector('input, select, textarea')
      }).at(-1)
      if (byLabel) return byLabel.querySelector('input, select, textarea')
      return [...document.querySelectorAll('input, select, textarea')].filter((e) => vis(e) && (e.getAttribute('aria-label') ?? '').startsWith(label)).at(-1) ?? null
    }, label)
    const el = handle.asElement()
    if (el) {
      if ((await el.evaluate((e) => e.tagName)) === 'SELECT') {
        await el.evaluate((e, v) => {
          const opt = [...e.options].find((o) => o.value === v || o.textContent.trim().startsWith(v))
          if (!opt) throw new Error('no option ' + v)
          e.value = opt.value; e.dispatchEvent(new Event('change', { bubbles: true }))
        }, value)
      } else {
        await el.click({ clickCount: 3 }); await el.evaluate((e) => { e.select?.() }); await page.keyboard.press('Backspace'); await el.type(String(value))
      }
      await sleep(100); return
    }
    await sleep(150)
  }
  throw new Error(`no field "${label}"`)
}

export const text = (page) => page.evaluate(() => document.body.innerText)
export async function waitText(page, t, timeout = 10000) {
  const end = Date.now() + timeout
  while (Date.now() < end) { if ((await text(page)).includes(t)) return; await sleep(200) }
  throw new Error(`text not found: "${t}"`)
}
export async function waitGone(page, t, timeout = 10000) {
  const end = Date.now() + timeout
  while (Date.now() < end) { if (!(await text(page)).includes(t)) return; await sleep(200) }
  throw new Error(`text still there: "${t}"`)
}

/** Signs in on the login page with a test phone (the code is shown on screen on a test server). Returns when the next screen is up. */
export async function signIn(page, phone, name = 'Test Owner') {
  await page.goto(BASE + '/login', { waitUntil: 'networkidle0' })
  await fill(page, 'Mobile number', phone)
  const codeBox = '[data-testid="otp-code"], input[autocomplete="one-time-code"]'
  for (let attempt = 0; ; attempt++) {
    await click(page, 'Send code')
    // the server asks for a short wait between codes (per number and per address): wait it out and ask again
    const got = await Promise.race([
      page.waitForSelector(codeBox, { visible: true, timeout: 8000 }).then(() => 'code', () => 'none'),
      page.waitForFunction(() => /wait|too many/i.test(document.body.innerText), { timeout: 8000 }).then(() => 'wait', () => 'none'),
    ])
    if (got === 'code' || (await page.$(codeBox))) break
    if (attempt >= 3) throw new Error('no sign-in code after waiting')
    await sleep(31000)
  }
  const code = await page.$eval('[data-testid="otp-code"], input[autocomplete="one-time-code"]', (e) => e.value)
  if (code.length !== 6) throw new Error('the sign-in code is not shown on screen')
  try { await fill(page, 'Your name', name, { timeout: 1500 }) } catch { /* only asked the first time */ }
  await click(page, 'Sign in', { exact: true })
  await page.waitForFunction(() => !location.pathname.startsWith('/login'), { timeout: 15000 })
}

/** A plain API call from Node (no cookies): sign in as [phone] and get a bearer token. */
export async function apiCall(method, path, body, headers = {}) {
  const r = await fetch(API + path, { method, headers: { 'Content-Type': 'application/json', 'X-Tellex': '1', ...headers }, body: body ? JSON.stringify(body) : undefined })
  const t = await r.text()
  let json = null; try { json = t ? JSON.parse(t) : null } catch { /* not json */ }
  return { status: r.status, json, text: t }
}
export async function apiLogin(phone, name = 'Test Owner') {
  const otp = (await apiCall('POST', '/v1/auth/otp', { phone })).json?.testCode
  if (!otp) throw new Error('no test code for ' + phone + ' (is it listed as a tester?)')
  const r = await apiCall('POST', '/v1/auth/verify', { phone, code: otp, name })
  if (r.status !== 200) throw new Error('verify failed ' + r.status + ' ' + r.text)
  return { Authorization: 'Bearer ' + r.json.token }
}

/** Runs named steps, prints PASS/FAIL, and exits 1 at the end if any failed (or the page logged errors, when [strict]). */
export function runner(title, { strict = true } = {}) {
  const results = []
  let failed = false
  return {
    async step(name, fn) {
      if (failed) { results.push('SKIP ' + name); return }
      try { await fn(); results.push('PASS ' + name) } catch (e) { failed = true; results.push('FAIL ' + name + ': ' + e.message) }
    },
    async done(browser) {
      const ps = [...new Set(problems)]
      console.log(`== ${title}\n` + results.join('\n'))
      if (ps.length) console.log(`-- ${ps.length} console error(s) / failed call(s):\n` + ps.slice(0, 30).join('\n'))
      await browser?.close()
      process.exit(failed || (strict && ps.length) ? 1 : 0)
    },
    get failed() { return failed },
    async onFail(browser) {
      for (const p of (await Promise.all(browser.browserContexts().map((c) => c.pages()))).flat()) await snap(p, 'FAIL', 'failures').catch(() => {})
    },
  }
}
