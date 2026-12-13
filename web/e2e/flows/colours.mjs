// The restaurant's colour: the owner picks one on the website (Settings, Colours), every screen of that restaurant follows
// (the console at once, a counter screen live), sign-in pages always show the default, and reset goes back.
import { BASE, PHONES, click, fill, launch, runner, signIn, sleep, snap, waitText, watch } from '../lib.mjs'

const t = runner('colours')
const browser = await launch()
const owner = watch(await (await browser.createBrowserContext()).newPage(), 'owner')
let oid = '', biz = '', code = ''
const cssVar = (p, v) => p.evaluate((v) => getComputedStyle(document.documentElement).getPropertyValue(v).trim(), v)
const waitVar = (p, v, want, ms = 10000) => p.waitForFunction((v, want) => getComputedStyle(document.documentElement).getPropertyValue(v).trim().toUpperCase() === want, { timeout: ms }, v, want)
  .catch(async () => { throw new Error(`${v} is ${await cssVar(p, v)}, wanted ${want}`) })
const DEFAULT = '#8852FB'
try {
  await t.step('sign in and set up a restaurant', async () => {
    await signIn(owner, PHONES.colours, 'Asha Verma'); await waitText(owner, 'Set up your restaurant')
    await fill(owner, 'Restaurant / brand name', 'Colour Cafe'); await click(owner, 'Start', { exact: true })
    await owner.waitForFunction(() => location.pathname.includes('/start'), { timeout: 10000 })
    oid = owner.url().split('/o/')[1].split('/')[0]
    biz = (await owner.evaluate(async () => (await (await fetch('/v1/businesses', { credentials: 'include' })).json())[0].id))
  })
  await t.step('the DineX purple is the default', async () => {
    await waitVar(owner, '--brand', DEFAULT)
  })
  await t.step('Settings has a Colours tab for the owner', async () => {
    await owner.goto(`${BASE}/o/${oid}/settings`, { waitUntil: 'networkidle0' })
    await click(owner, 'Colours', { exact: true }); await waitText(owner, 'Your colour')
    await snap(owner, 'colours-default')
  })
  await t.step('a light colour previews with dark text and says so', async () => {
    await fill(owner, 'Colour code', '#FFE600')
    await waitText(owner, 'light colour, so text on buttons will be dark')
    await owner.waitForFunction(() => getComputedStyle(document.querySelector('[data-testid="colour-preview"]')).getPropertyValue('--brand').trim().toUpperCase() === '#FFE600', { timeout: 8000 })
    if ((await cssVar(owner, '--brand')) !== DEFAULT) throw new Error('the page changed before saving')
    await snap(owner, 'colours-yellow')
  })
  await t.step('a bad code cannot be saved', async () => {
    await fill(owner, 'Colour code', 'blue')
    await waitText(owner, 'Type 6 digits')
    const off = await owner.$eval('[data-testid="colour-save"]', (b) => b.disabled)
    if (!off) throw new Error('Save was allowed for a bad colour')
  })
  await t.step('a darker blue is saved and the whole console follows at once', async () => {
    await fill(owner, 'Colour code', '#1E40AF'); await sleep(600)
    await click(owner, 'Save colour'); await waitText(owner, 'Colour saved')
    await waitVar(owner, '--brand', '#1E40AF'); await waitVar(owner, '--on-brand', '#FFFFFF')
    await snap(owner, 'colours-blue')
  })
  await t.step('a counter screen of this restaurant shows it, and follows a change live', async () => {
    const h = { 'X-Tellex': '1', 'Content-Type': 'application/json' }
    code = await owner.evaluate(async (oid) => (await (await fetch(`/v1/outlets/${oid}/device-codes`, { method: 'POST', credentials: 'include', headers: { 'X-Tellex': '1', 'Content-Type': 'application/json' }, body: JSON.stringify({ kind: 'KITCHEN', name: 'Kitchen' }) })).json()).code, oid)
    const kds = watch(await (await browser.createBrowserContext()).newPage(), 'kitchen')
    await kds.goto(`${BASE}/pos/register?code=${code}`, { waitUntil: 'networkidle0' })
    await click(kds, 'Set up'); await kds.waitForFunction(() => location.pathname === '/kitchen', { timeout: 10000 })
    await waitVar(kds, '--brand-dark', (await owner.evaluate(async (b) => (await (await fetch(`/v1/businesses/${b}/theme`, { credentials: 'include' })).json()).tokens.primaryDark, biz)).toUpperCase())
    await sleep(1500)   // let its live connection start
    const r = await owner.evaluate(async (b) => (await fetch(`/v1/businesses/${b}/theme`, { method: 'PUT', credentials: 'include', headers: { 'X-Tellex': '1', 'Content-Type': 'application/json' }, body: JSON.stringify({ primary: '#0A7D3E' }) })).status, biz)
    if (r !== 200) throw new Error('save ' + r)
    await waitVar(kds, '--brand', '#0A7D3E')
    await snap(kds, 'colours-kitchen-green')
    // the sign-in page of the same browser profile never shows a restaurant's colour
    await kds.goto(`${BASE}/login`, { waitUntil: 'networkidle0' })
    await waitVar(kds, '--brand', DEFAULT)
  })
  await t.step('sign-in pages and a fresh visit use the default; the console comes back with the saved colour', async () => {
    const fresh = watch(await (await browser.createBrowserContext()).newPage(), 'fresh')
    await fresh.goto(`${BASE}/login`, { waitUntil: 'networkidle0' }); await waitVar(fresh, '--brand', DEFAULT)
    await owner.goto(`${BASE}/o/${oid}/overview`, { waitUntil: 'networkidle0' }); await waitVar(owner, '--brand', '#0A7D3E')
  })
  await t.step('reset goes back to the purple', async () => {
    await owner.goto(`${BASE}/o/${oid}/settings`, { waitUntil: 'networkidle0' })
    await click(owner, 'Colours', { exact: true }); await waitText(owner, 'Your colour')
    await click(owner, 'Reset to'); await click(owner, 'Go back', { within: '[role=dialog]' })
    await waitVar(owner, '--brand', DEFAULT)
  })
} catch (e) { console.log('UNEXPECTED', e) }
if (t.failed) await t.onFail(browser)
await t.done(browser)
