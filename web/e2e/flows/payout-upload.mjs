// The payout check: a small Zomato payout file uploaded through the website is read and listed. (Big files are slow on a small database: see docs.)
import { ADMINS, BASE, PHONES, apiCall, apiLogin, click, launch, runner, signIn, fill, sleep, text, waitText, watch } from '../lib.mjs'

const t = runner('payout file check')
const browser = await launch()
const p = watch(await (await browser.createBrowserContext()).newPage(), 'owner')
let oid = ''
try {
  await t.step('sign in and create a restaurant', async () => {
    await signIn(p, PHONES.payout); await waitText(p, 'Set up your restaurant')
    await fill(p, 'Restaurant / brand name', 'Payout Cafe'); await click(p, 'Start', { exact: true })
    await p.waitForFunction(() => location.pathname.includes('/start')); oid = p.url().split('/o/')[1].split('/')[0]
  })
  await t.step('the admin switches on the payout check', async () => {
    const r = await apiCall('POST', `/v1/admin/outlets/${oid}/plan`, { addons: 'RECON' }, await apiLogin(ADMINS.payout, 'Admin'))
    if (r.status !== 200) throw new Error('plan ' + r.status)
  })
  await t.step('upload a small payout file', async () => {
    await p.goto(`${BASE}/o/${oid}/payouts`, { waitUntil: 'networkidle0' })
    const rows = ['Order ID,Order Date,Net Payout,Commission', ...Array.from({ length: 40 }, (_, i) => `ZOM-${i},2026-12-01,${100 + i}.00,${i % 9}.00`)]
    const res = await p.evaluate(async (oid, body) => {
      const r = await fetch(`/v1/outlets/${oid}/payout-files?platform=ZOMATO&name=small.csv`, { method: 'POST', credentials: 'include', headers: { 'X-Tellex': '1', 'Content-Type': 'text/csv' }, body: new Blob([body]) })
      return { status: r.status, text: (await r.text()).slice(0, 200) }
    }, oid, rows.join('\n'))
    if (res.status !== 200) throw new Error('upload ' + res.status + ' ' + res.text)
    await p.reload({ waitUntil: 'networkidle0' }); await click(p, 'Payout file check'); await sleep(800)
    if (!(await text(p)).includes('small.csv')) throw new Error('the uploaded file is not listed')
  })
} catch (e) { console.log('UNEXPECTED', e) }
if (t.failed) await t.onFail(browser)
await t.done(browser)
