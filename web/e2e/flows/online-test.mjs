// The test server as the teammate uses it, with no domain: sign in, create a restaurant through the website address,
// the admin switches on online orders, the Test integrator is connected, a pretend Zomato order shows on a second screen live, then is cancelled.
import { ADMINS, BASE, PHONES, apiCall, apiLogin, click, fill, launch, runner, signIn, sleep, text, waitText, watch } from '../lib.mjs'

const t = runner('online orders (test integrator)')
const browser = await launch()
const ctx = await browser.createBrowserContext()
const p = watch(await ctx.newPage(), 'owner')
const cdp = await p.createCDPSession(); await cdp.send('Network.enable')
const sockets = []; cdp.on('Network.webSocketCreated', (e) => sockets.push(e.url))
let oid = '', watcher
const call = (method, path, body) => p.evaluate(async (method, path, body) => {
  const r = await fetch(path, { method, credentials: 'include', headers: { 'X-Tellex': '1', 'Content-Type': 'application/json' }, body: body ? JSON.stringify(body) : undefined })
  return { status: r.status, body: await r.json().catch(() => null) }
}, method, path, body)
try {
  await t.step('the sign-in page says it is a test server', async () => { await p.goto(BASE + '/login', { waitUntil: 'networkidle0' }); await waitText(p, 'Test server') })
  await t.step('sign in and create the restaurant through the website address', async () => {
    await signIn(p, PHONES.online); await waitText(p, 'Set up your restaurant')
    await fill(p, 'Restaurant / brand name', 'Test Dhaba'); await click(p, 'Start', { exact: true })
    await p.waitForFunction(() => location.pathname.includes('/start'))
    oid = p.url().split('/o/')[1].split('/')[0]
  })
  await t.step('a small menu', async () => {
    const k = (await call('POST', `/v1/outlets/${oid}/kitchens`, { name: 'Main Kitchen' })).body.id
    const cat = (await call('POST', `/v1/outlets/${oid}/categories`, { name: 'Mains', kitchenId: k })).body.id
    for (const [code, name, price] of [['D1', 'Dal Tadka', 18000], ['P1', 'Paneer Butter Masala', 26000], ['N1', 'Butter Naan', 5000]])
      if ((await call('POST', `/v1/outlets/${oid}/items`, { code, name, categoryId: cat, prices: { dineIn: price }, taxBps: 500 })).status !== 200) throw new Error('item ' + name)
  })
  await t.step('the admin switches on online orders', async () => {
    const h = await apiLogin(ADMINS.online, 'Admin')
    const r = await apiCall('POST', `/v1/admin/outlets/${oid}/plan`, { addons: 'ONLINE,RECON' }, h)
    if (r.status !== 200) throw new Error('plan ' + r.status + ' ' + r.text)
  })
  await t.step('connect the Test integrator', async () => {
    await p.goto(`${BASE}/o/${oid}/online`, { waitUntil: 'networkidle0' })
    await click(p, 'Connection')
    await p.waitForFunction(() => [...document.querySelectorAll('select')].some((s) => [...s.options].some((o) => o.value === 'TEST')), { timeout: 8000 }).catch(() => { throw new Error('Test integrator not offered') })
    await p.evaluate(() => { const s = [...document.querySelectorAll('select')].find((s) => [...s.options].some((o) => o.value === 'TEST')); s.value = 'TEST'; s.dispatchEvent(new Event('change', { bubbles: true })) })
    await waitText(p, 'No account needed')
    await click(p, 'Connect', { exact: true }); await sleep(800)
  })
  await t.step('a pretend order reaches a second screen live', async () => {
    watcher = watch(await ctx.newPage(), 'watcher')
    await watcher.goto(`${BASE}/o/${oid}/online`, { waitUntil: 'networkidle0' }); await waitText(watcher, 'Test orders'); await sleep(1500)
    await click(p, 'Live orders'); await waitText(p, 'Test orders')
    await click(p, 'Send a Zomato test order')
    await watcher.waitForFunction(() => document.body.innerText.includes('TEST-'), { timeout: 8000 })
    if (!sockets.some((u) => /^wss?:\/\/[^/]+\/v1\/live\?ticket=/.test(u))) throw new Error('no live connection with a one-use pass')
  })
  await t.step('the customer cancels and the other screen hears it', async () => {
    await click(p, 'Timeline & details'); await waitText(p, 'play the platform'); await click(p, 'Customer cancelled'); await sleep(1000)
    await watcher.waitForFunction(() => document.body.innerText.includes('Finished in the last few hours (1)'), { timeout: 8000 })
  })
} catch (e) { console.log('UNEXPECTED', e) }
if (t.failed) await t.onFail(browser)
await t.done(browser)
