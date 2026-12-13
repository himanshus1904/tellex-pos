// Contact sheets of the built brochure pages (2x2 per image) for checking by eye: out/sheets/NN.png
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createRequire } from 'node:module'
const puppeteer = createRequire(new URL('../web/package.json', import.meta.url))('puppeteer-core')
const here = path.dirname(fileURLToPath(import.meta.url))
const pagesDir = path.join(here, 'out', 'pages'), outDir = path.join(here, 'out', 'sheets')
fs.mkdirSync(outDir, { recursive: true })
const files = fs.readdirSync(pagesDir).filter((f) => f.endsWith('.png')).sort()
const exe = process.env.CHROME || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'
const browser = await puppeteer.launch({ executablePath: exe, headless: true })
const page = await browser.newPage()
await page.setViewport({ width: 1920, height: 1080 })
for (let i = 0; i < files.length; i += 4) {
  const group = files.slice(i, i + 4)
  const html = `<body style="margin:0;display:grid;grid-template-columns:960px 960px;grid-auto-rows:540px;background:#000;gap:0">${group.map((f) => `<img src="file://${path.join(pagesDir, f)}" style="width:960px;height:540px;display:block;border:1px solid #888;box-sizing:border-box">`).join('')}</body>`
  fs.writeFileSync(path.join(outDir, 'tmp.html'), html)
  await page.goto('file://' + path.join(outDir, 'tmp.html'))
  await page.screenshot({ path: path.join(outDir, String(i / 4 + 1).padStart(2, '0') + '.png') })
}
fs.rmSync(path.join(outDir, 'tmp.html'))
await browser.close()
console.log('sheets:', Math.ceil(files.length / 4))
