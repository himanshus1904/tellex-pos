// A quick look at the website at phone width (390 x 844): node brochure/mobile-check.mjs [pages...]. Images go to the path in MOBILE_OUT.
import fs from 'node:fs'
import path from 'node:path'
import { BASE, lib, seed } from './demo.mjs'
const S = seed(), out = process.env.MOBILE_OUT || '/tmp/dinex-mobile'
fs.mkdirSync(out, { recursive: true })
const browser = await lib.launch()
const ctx = await browser.createBrowserContext()
const p = await ctx.newPage()
await p.setViewport({ width: 390, height: 844, deviceScaleFactor: 2, isMobile: true, hasTouch: true })
await p.goto(BASE + '/', { waitUntil: 'networkidle0' })
await p.setCookie(...JSON.parse(fs.readFileSync(path.join(path.dirname(new URL(import.meta.url).pathname), '.run', 'cookies-owner.json'), 'utf8')))
const pages = process.argv.slice(2).length ? process.argv.slice(2) : ['overview', 'bills', 'dashboard', 'online', 'customers', 'menu']
for (const k of pages) {
  await p.goto(`${BASE}/o/${S.outlet}/${k}`, { waitUntil: 'networkidle0' }); await lib.sleep(1500)
  await p.screenshot({ path: path.join(out, `m-${k}.png`) }); console.log('shot', k)
}
await browser.close()
