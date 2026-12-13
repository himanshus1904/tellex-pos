// The shots that need someone to use the product first: a counter taking orders, the kitchen and order-ready screens,
// drawers, online orders, Ask AI, the colour change. Registered by shoot.mjs; each name can be run on its own:
//   node brochure/shoot.mjs pos online ai ...
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { API, BASE, lib, login, must, seed } from './demo.mjs'
const here = path.dirname(fileURLToPath(import.meta.url))
const RUN = path.join(here, '.run')
const { clickTest, PHONES, apiCall } = lib

export function register(api, def) {
  const { owner, page, browser, S, go, snap, click, fill, sleep, text, waitText, servePast } = api
  const O = (k) => `/o/${S.outlet}/${k}`
  const ownerToken = () => login(PHONES.shots, 'Asha Verma')

  /** A browser device (counter, kitchen, order board): registered once with a code from the website, then its cookies are reused. */
  async function device(key, kind, name, start) {
    const cf = path.join(RUN, `cookies-${key}.json`)
    const ctx = await browser.createBrowserContext()
    const p = await page(ctx)
    await p.goto(BASE + '/', { waitUntil: 'networkidle0' })
    if (fs.existsSync(cf)) await p.setCookie(...JSON.parse(fs.readFileSync(cf, 'utf8')))
    await p.goto(BASE + start, { waitUntil: 'networkidle0' })
    if (new URL(p.url()).pathname.startsWith('/pos/register') || !(await p.cookies()).some((c) => /dx|tlx|device/i.test(c.name))) {
      const code = (await must('POST', `/v1/outlets/${S.outlet}/device-codes`, { kind, name }, await ownerToken())).code
      await p.goto(`${BASE}/pos/register?code=${code}`, { waitUntil: 'networkidle0' })
      await click(p, 'Set up'); await sleep(1200)
      fs.writeFileSync(cf, JSON.stringify(await p.cookies()), { mode: 0o600 })
      await p.goto(BASE + start, { waitUntil: 'networkidle0' })
    }
    return p
  }
  const signInStaff = async (p, who, pin) => {
    await sleep(1500)
    if (!(await text(p)).includes('Who is working?')) return          // still signed in after a reload
    await click(p, who)
    for (const d of pin) await click(p, d, { exact: true })
    await click(p, 'OK', { exact: true }); await waitText(p, 'Tables', 15000); await sleep(800)
  }
  /** Clicks a table row (or card) by the text in it. */
  const clickRow = async (p, t) => {
    const ok = await p.evaluate((t) => {
      const el = [...document.querySelectorAll('tr.click, tbody tr, .row-click, [data-row]')].find((r) => (r.textContent ?? '').includes(t) && r.getBoundingClientRect().height > 0)
      if (!el) return false
      el.scrollIntoView({ block: 'center' }); el.click(); return true
    }, t)
    if (!ok) throw new Error('no row with ' + t)
    await sleep(1200)
  }
  const addItem = async (p, n) => {
    await p.waitForSelector('[data-testid="menu-item"]', { visible: true })
    const have = (await p.$$('[data-testid="menu-item"]')).length
    await clickTest(p, 'menu-item', n % have)
    if (await p.$('[role=dialog]')) { await click(p, 'Add ·', { within: '[role=dialog]' }); await sleep(250) }
  }

  // ---------------------------------------------------------------- counter, kitchen and order-ready board
  def('pos', async () => {
    servePast(S.running)
    const pos = await device('counter', 'POS_WEB', 'Counter PC', '/pos')
    await signInStaff(pos, 'Ravi', '2580')
    // three tables are eating: take their orders and send the KOTs
    for (const [t, items] of [[1, [0, 2, 5]], [3, [1, 4, 8, 9]], [6, [3, 6]]]) {
      await click(pos, 'Tables', { exact: true }); await clickTest(pos, 'table', t)
      await pos.waitForSelector('[data-testid="menu-item"]')
      for (const i of items) await addItem(pos, i)
      await click(pos, 'Send KOT'); await waitText(pos, 'KOT', 8000); await sleep(500)
    }
    await click(pos, 'Tables', { exact: true }); await sleep(4500); await snap(pos, 'pos-tables')

    // a new order being taken, with sizes, add-ons and a note one tap away
    await clickTest(pos, 'table', 0); await pos.waitForSelector('[data-testid="menu-item"]')
    await click(pos, 'Main Course', { exact: true }); await sleep(500)
    for (const i of [0, 1, 4]) await addItem(pos, i)
    await click(pos, 'Breads', { exact: true }); await sleep(400); await addItem(pos, 0); await addItem(pos, 0)
    await click(pos, 'Rice', { exact: true }); await sleep(500)
    await click(pos, 'Mutton Biryani'); await sleep(900); await snap(pos, 'pos-sizes')       // sizes and add-ons one tap away
    await click(pos, 'Add ·', { within: '[role=dialog]' }); await sleep(500)
    await pos.evaluate(() => { const n = document.querySelector('.cart input, aside input'); n?.focus() })
    await sleep(600); await snap(pos, 'pos-order')

    // the bill of a running table: discount, then the pay screen
    await click(pos, 'Tables', { exact: true }).catch(() => {})
    await pos.goto(BASE + '/pos', { waitUntil: 'networkidle0' }); await signInStaff(pos, 'Ravi', '2580')
    await clickTest(pos, 'table', 1); await pos.waitForSelector('[data-testid="menu-item"]')
    await click(pos, 'Bill', { exact: true }); await waitText(pos, 'Make bill')
    await fill(pos, 'Discount', 'PERCENT'); await sleep(300)
    const pct = await pos.$('[role=dialog] input[inputmode=decimal]'); if (pct) { await pct.click({ clickCount: 3 }); await pct.type('10') }
    await fill(pos, 'Reason for discount', 'Regular guest'); await sleep(1200); await snap(pos, 'pos-discount')
    await click(pos, 'Make bill'); await waitText(pos, 'To pay'); await sleep(900); await snap(pos, 'pos-pay')
    await click(pos, 'Paid ₹'); await sleep(1200)

    // three takeaway customers are waiting for their food
    await pos.goto(BASE + '/pos', { waitUntil: 'networkidle0' }); await signInStaff(pos, 'Ravi', '2580')
    for (const items of [[0, 1], [2, 3], [1, 4]]) {
      await click(pos, '+ Takeaway'); await pos.waitForSelector('[data-testid="menu-item"]', { visible: true })
      await click(pos, 'Main Course', { exact: true }); await sleep(300)
      for (const i of items) await addItem(pos, i)
      await click(pos, 'Send KOT'); await waitText(pos, 'KOT', 8000); await sleep(500)
      await click(pos, 'Tables', { exact: true }); await sleep(500)
    }

    // the kitchen screen sees the tickets live; one is started, two takeaways are ready
    const kds = await device('kitchen', 'KITCHEN', 'Kitchen screen', '/kitchen')
    await sleep(2500)
    const act = (btn, only, n) => kds.evaluate((btn, only, n) => {
      const cards = [...document.querySelectorAll('button')].filter((b) => (b.textContent ?? '').trim() === btn).map((b) => { let e = b; while (e && !/^KOT \d+/.test((e.textContent ?? '').trim())) e = e.parentElement; return { b, e } })
        .filter((c) => c.e && (!only || c.e.textContent.includes(only)))
      const hit = cards[n]; if (!hit) return false; hit.b.click(); return true
    }, btn, only, n)
    await act('Start', 'Table T7', 0); await sleep(900)                       // a table's ticket is being cooked
    await snap(kds, 'kitchen')
    for (const n of [2, 3]) { await act('Start', 'Takeaway', n); await sleep(700); await act('Ready', 'Takeaway', n); await sleep(700) }
    const board = await device('display', 'DISPLAY', 'Order board', '/display')
    await sleep(2500); await snap(board, 'display')
    for (const p of [kds, board, pos]) await p.close().catch(() => {})
  })

  // ---------------------------------------------------------------- drawers and tabs on the website
  def('bills-drawer', async () => {
    const p = await owner(); await go(p, O('bills')); await click(p, 'Last 7 days'); await sleep(1200)
    await clickRow(p, '403'); await snap(p, 'bills-drawer'); await p.close()
  })
  def('customer-drawer', async () => {
    const p = await owner(); await go(p, O('customers')); await clickRow(p, 'Vikram Joshi'); await snap(p, 'customer-drawer'); await p.close()
  })
  def('menu-sizes', async () => {
    const p = await owner(); await go(p, O('menu')); await click(p, 'Sizes & add-ons'); await sleep(1000); await snap(p, 'menu-sizes')
    await click(p, 'Import'); await sleep(900); await snap(p, 'menu-import')
    await go(p, O('menu')); await clickRow(p, 'Mutton Biryani').catch(async () => { await p.type('input[type=search], input[placeholder*=Search]', 'Biryani'); await sleep(800); await clickRow(p, 'Mutton Biryani') }); await snap(p, 'menu-item'); await p.close()
  })
  def('online-order', async () => {
    const W = await ownerToken()
    for (const platform of ['zomato', 'swiggy', 'zomato']) await apiCall('POST', `/v1/outlets/${S.outlet}/online/test-order`, { platform }, W)
    const p = await owner(); await go(p, O('online')); await sleep(1200); await snap(p, 'online-order')
    await click(p, 'Menu & items'); await sleep(1500); await snap(p, 'online-menu')
    await click(p, 'Connection'); await sleep(900); await snap(p, 'online-connection'); await p.close()
  })
  def('team-masked', async () => {
    const p = await owner(); await go(p, O('team'))
    await p.evaluate(() => { for (const e of document.querySelectorAll('td, .mono')) if (/^98\d{8}$/.test((e.textContent ?? '').trim())) e.textContent = '98765 43200' })
    await snap(p, 'team'); await p.close()
  })
  def('ai', async () => {
    const p = await owner(); await go(p, O('ai'))
    const box = await p.waitForSelector('textarea, input[type=text]', { visible: true, timeout: 10000 })
    await box.click(); await box.type('Show my top 5 items by sales in the last 30 days.')
    await p.keyboard.press('Enter')
    const t0 = Date.now()
    await sleep(2500)
    await p.waitForFunction(() => ![...document.querySelectorAll('button')].some((b) => (b.textContent ?? '').trim() === 'Stop') && document.body.innerText.length > 600, { timeout: 120000 }).catch(() => {})
    await sleep(2500); console.log('  ai answered in', Math.round((Date.now() - t0) / 1000), 's'); await snap(p, 'ai'); await p.close()
  })
  def('payouts-file', async () => {
    const W = await ownerToken()
    const rows = ['Order ID,Order Date,Net Payout,Commission', ...Array.from({ length: 45 }, (_, i) => `ZOM-${5000 + i},2026-12-0${1 + (i % 7)},${180 + (i * 7) % 300}.00,${(i * 3) % 40}.00`)]
    const r = await fetch(`${API}/v1/outlets/${S.outlet}/payout-files?platform=ZOMATO&name=zomato-week-49.csv`, { method: 'POST', headers: { ...W, 'X-DineX': '1', 'Content-Type': 'text/csv' }, body: rows.join('\n') })
    console.log('  payout file upload', r.status)
    const p = await owner(); await go(p, O('payouts')); await click(p, 'Rate card & cycle'); await sleep(900); await snap(p, 'payouts-rate')
    await click(p, 'Payout file check'); await sleep(1500); await snap(p, 'payouts-file'); await p.close()
  })
  // last: the restaurant's colour changes everywhere, then goes back
  def('colours-green', async () => {
    const p = await owner(); await go(p, O('colours'))
    await p.evaluate(() => { const b = [...document.querySelectorAll('button[aria-label], button.swatch, .swatches button')]; b[3]?.click() })
    await sleep(900); await snap(p, 'colours-pick')
    await click(p, 'Save colour'); await sleep(1500)
    await go(p, O('overview')); await snap(p, 'colours-green')
    await go(p, O('colours')); await p.evaluate(() => { const b = [...document.querySelectorAll('button[aria-label], button.swatch, .swatches button')]; b[0]?.click() }); await sleep(500)
    await click(p, 'Save colour').catch(() => {}); await sleep(1200); await p.close()
  })
}
