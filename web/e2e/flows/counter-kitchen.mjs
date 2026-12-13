// New restaurant: sign in, set up, register a browser counter and a kitchen screen, take an order, send the KOT,
// the kitchen sees it live, bill and pay, and the back office shows the bill.
import { BASE, PHONES, click, clickTest, fill, launch, runner, signIn, sleep, snap, text, waitText, watch } from '../lib.mjs'

const t = runner('counter and kitchen')
const browser = await launch()
const owner = watch(await (await browser.createBrowserContext()).newPage(), 'owner')
let oid = '', posCode = '', kdsCode = ''
try {
  await t.step('sign in with the code shown on screen', async () => {
    await signIn(owner, PHONES.counter, 'Asha Verma')
    await waitText(owner, 'Set up your restaurant')
  })
  await t.step('set up the restaurant', async () => {
    await fill(owner, 'Restaurant / brand name', 'Spice Route'); await fill(owner, 'This outlet', 'MG Road'); await fill(owner, 'City', 'Pune')
    await click(owner, 'Start', { exact: true })
    await owner.waitForFunction(() => location.pathname.includes('/start'), { timeout: 10000 })
    oid = owner.url().split('/o/')[1].split('/')[0]
  })
  await t.step('sample menu and tables', async () => {
    await click(owner, 'Load sample menu'); await sleep(1200)
    await click(owner, 'Add 10 tables'); await sleep(1200)
    await owner.goto(`${BASE}/o/${oid}/menu`, { waitUntil: 'networkidle0' })
    if (!/Paneer|Dal|Naan|Roti|Tea|Chai/i.test(await text(owner))) throw new Error('no sample items visible')
  })
  await t.step('add a cashier with a PIN', async () => {
    await owner.goto(`${BASE}/o/${oid}/staff`, { waitUntil: 'networkidle0' })
    await click(owner, 'Add staff')
    await fill(owner, 'Name', 'Ravi'); await fill(owner, 'Role', 'CASHIER'); await fill(owner, 'PIN', '4826')
    await click(owner, 'Save', { within: '[role=dialog]' })
    await waitText(owner, 'Ravi')
  })
  const getCode = async (kind) => {
    await owner.goto(`${BASE}/o/${oid}/devices`, { waitUntil: 'networkidle0' })
    await click(owner, 'Add device')
    await owner.evaluate((l) => { [...document.querySelectorAll('[role=dialog] label')].find((x) => x.textContent.includes(l)).querySelector('input').click() }, kind)
    await click(owner, 'Get code')
    await owner.waitForSelector('[data-testid="device-code"]')
    const c = await owner.$eval('[data-testid="device-code"]', (e) => e.textContent.trim())
    await click(owner, 'Done')
    return c
  }
  await t.step('get device codes', async () => {
    posCode = await getCode('Browser counter'); kdsCode = await getCode('Kitchen screen')
    if (!/^[A-Z2-9]{4}-[A-Z2-9]{4}$/.test(posCode)) throw new Error('bad code ' + posCode)
  })
  const pos = watch(await (await browser.createBrowserContext()).newPage(), 'counter')
  await t.step('register the browser counter', async () => {
    await pos.goto(`${BASE}/pos/register?code=${posCode}`, { waitUntil: 'networkidle0' })
    await click(pos, 'Set up'); await waitText(pos, 'Who is working?')
  })
  await t.step('staff PIN sign-in', async () => {
    await click(pos, 'Ravi')
    for (const d of '4826') await click(pos, d, { exact: true })
    await click(pos, 'OK', { exact: true }); await waitText(pos, 'Tables')
  })
  await t.step('start the day', async () => {
    await click(pos, 'Day', { exact: true }); await fill(pos, 'Cash in the drawer now', '1000'); await click(pos, 'Start day'); await waitText(pos, 'Close the day')
  })
  const kds = watch(await (await browser.createBrowserContext()).newPage(), 'kitchen')
  await t.step('register the kitchen screen', async () => {
    await kds.goto(`${BASE}/pos/register?code=${kdsCode}`, { waitUntil: 'networkidle0' })
    await click(kds, 'Set up'); await kds.waitForFunction(() => location.pathname === '/kitchen', { timeout: 10000 }); await waitText(kds, 'No open KOTs')
  })
  await t.step('take an order and send the KOT', async () => {
    await click(pos, 'Tables', { exact: true })
    await clickTest(pos, 'table', 0)
    await clickTest(pos, 'menu-item', 0)
    if (await pos.$('[role=dialog]')) await click(pos, 'Add ·', { within: '[role=dialog]' })
    await clickTest(pos, 'menu-item', 1)
    if (await pos.$('[role=dialog]')) await click(pos, 'Add ·', { within: '[role=dialog]' })
    await click(pos, 'Send KOT'); await waitText(pos, 'KOT 1')
  })
  await t.step('the kitchen sees the KOT live', async () => {
    await waitText(kds, 'KOT 1', 8000)
    await click(kds, 'Start', { exact: true }); await waitText(kds, 'Ready'); await click(kds, 'Ready', { exact: true })
  })
  await t.step('bill and pay', async () => {
    await click(pos, 'Bill', { exact: true }); await waitText(pos, 'Make bill'); await click(pos, 'Make bill')
    await waitText(pos, 'To pay'); await click(pos, 'Paid ₹'); await waitText(pos, 'Paid')
  })
  await t.step('the back office shows the paid bill', async () => {
    await owner.goto(`${BASE}/o/${oid}/bills`, { waitUntil: 'networkidle0' }); await sleep(800)
    if (!/paid/i.test(await text(owner))) throw new Error('no paid bill in the list')
  })
} catch (e) { console.log('UNEXPECTED', e) }
if (t.failed) await t.onFail(browser)
await t.done(browser)
