// Builds the brochure: out/brochure.html -> ../../DineX-Brochure.pdf (1920x1080 pages, clickable index).
//   node brochure/build.mjs            build the PDF
//   node brochure/build.mjs --pages    also write a small PNG of every page to out/pages (for checking by eye)
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createRequire } from 'node:module'
import { sections, features } from './content.mjs'
const puppeteer = createRequire(new URL('../web/package.json', import.meta.url))('puppeteer-core')

const here = path.dirname(fileURLToPath(import.meta.url))
const OUT = path.join(here, 'out'), SHOTS = path.join(here, 'shots')
fs.mkdirSync(OUT, { recursive: true })
const year = new Date().getFullYear()
const SITE = 'https://tellex-pos.vercel.app'
const LEGAL = `© ${year} Tellex Communications Private Limited. All rights reserved.`
const esc = (s) => String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
const have = (n) => fs.existsSync(path.join(SHOTS, n + '.jpg'))
const img = (n) => have(n) ? `<img src="../shots/${n}.jpg" alt="">` : `<div class="missing">screenshot pending: ${esc(n)}</div>`

const sec = Object.fromEntries(sections.map((s) => [s.id, s]))
// page numbers: 1 cover, 2 what is, 3 index, then one page per feature, then the closing page
const order = sections.flatMap((s) => features.filter((f) => f.section === s.id))
const pageOf = Object.fromEntries(order.map((f, i) => [f.id, i + 4]))
const total = order.length + 4

const browserFrame = (n, cls = '') => `<figure class="browser ${cls}"><div class="bar"><i></i><i></i><i></i></div>${img(n)}</figure>`
const phoneFrame = (n, cls = '') => `<figure class="phone ${cls}"><div class="screen">${img(n)}</div></figure>`

const flowMedia = (flow) => `<div class="media flow">${flow.map(([t, d], i) => `<div class="step">${i ? '<span class="arrow">&darr;</span>' : ''}<div class="card"><b>${esc(t)}</b><span>${esc(d)}</span></div></div>`).join('')}</div>`

function media(f) {
  if (f.layout === 'flow') return flowMedia(f.flow)
  if (f.layout === 'phone') {
    const small = (f.phones ?? []).length > 2 ? 'sm' : ''
    const phones = (f.phones ?? []).map((n) => phoneFrame(n, small)).join('')
    const wide = (f.shots ?? []).map((n) => browserFrame(n, 'beside')).join('')
    return `<div class="media phones ${wide ? 'withwide' : ''}">${wide}<div class="phonerow">${phones}</div></div>`
  }
  if (f.layout === 'two') return `<div class="media two">${(f.shots ?? []).map((n, i) => browserFrame(n, i ? 'b' : 'a')).join('')}</div>`
  return `<div class="media one">${(f.shots ?? []).map((n) => browserFrame(n)).join('')}</div>`
}

const header = (label, n) => `<header class="top"><img class="mini" src="../../web/public/logo.svg" alt="DineX"><span class="chip">${esc(label)}</span><span class="pg">${n} / ${total}</span></header>`
const footer = () => `<footer class="foot"><span>${esc(LEGAL)}</span><a href="#index">Index</a></footer>`

// Android phone screens come from a real phone. When they are missing, fall back to real screens of the
// same feature from the website (or a plain flow), never a made-up phone screen.
const withFallback = (f) => (f.layout === 'phone' && f.fallback && (f.phones ?? []).some((n) => !have(n))) ? { ...f, ...f.fallback } : f

const featurePage = (f0) => {
  const f = withFallback(f0)
  const s = sec[f.section]
  return `<section class="page feature" id="${f.id}">
  ${header(`${s.n}. ${s.title}`, pageOf[f.id])}
  <div class="body">
    <div class="text">
      <div class="tags">${f.tags.map((t) => `<span class="tag ${t === 'Add-on' ? 'addon' : ''}">${esc(t)}</span>`).join('')}</div>
      <h1>${esc(f.title)}</h1>
      <p class="hi">${esc(f.hi)}</p>
      <p class="lead">${esc(f.lead)}</p>
      <h3>How it works</h3>
      <ol>${f.steps.map((t, i) => `<li><b>${i + 1}</b><span>${esc(t)}</span></li>`).join('')}</ol>
      ${f.note ? `<p class="note">${esc(f.note)}</p>` : ''}
    </div>
    ${media(f)}
  </div>
  ${footer()}
</section>`
}

const cover = `<section class="page cover" id="cover">
  <img class="logo" src="../../web/public/logo-white.svg" alt="DineX">
  <div class="copy">
    <h1>Your restaurant,<br>one live system.</h1>
    <p class="hi">आपका रेस्टोरेंट, एक लाइव सिस्टम।</p>
    <p class="lead">Counter billing, waiter phones, kitchen screens, Zomato and Swiggy orders, GST bills and reports. Built for Indian restaurants, in English and Hindi.</p>
    <a class="go" href="#index">See what it does →</a>
  </div>
  <div class="hero">${browserFrame('overview')}</div>
  <footer class="foot light"><span>${esc(LEGAL)}</span></footer>
</section>`

const nodes = [
  ['Counter', 'Bills, tables, KOTs. Android app or any browser.'], ['Waiter phone', 'Takes orders at the table and sends them to the kitchen.'], ['Kitchen screen', 'Live tickets, timers and sound.'],
  ['Order-ready board', 'Preparing and Ready, for guests.'], ['Back office website', 'Menu, staff, reports, settings and money.'], ['Printers', 'KOTs and bills, via the DineX print helper too.'],
]
const what = `<section class="page what" id="what">
  ${header('What DineX is', 2)}
  <div class="body col">
    <h1>One system for the whole restaurant</h1>
    <p class="hi">पूरे रेस्टोरेंट के लिए एक सिस्टम</p>
    <p class="lead">Every screen is connected. An order sent from a waiter's phone is on the kitchen screen at once, and the paid bill shows on the owner's website without refreshing.</p>
    <div class="map">
      ${nodes.slice(0, 3).map(([t, d]) => `<div class="node"><b>${t}</b><span>${d}</span></div>`).join('')}
      <div class="hub"><b>DineX</b><span>live sync · gapless GST bill numbers · the Android counter keeps billing offline</span></div>
      ${nodes.slice(3).map(([t, d]) => `<div class="node"><b>${t}</b><span>${d}</span></div>`).join('')}
    </div>
  </div>
  ${footer()}
</section>`

const indexPage = `<section class="page index" id="index">
  ${header('Index', 3)}
  <div class="body col">
    <h1>What you can do with DineX</h1>
    <p class="hi">आप डाइनएक्स से क्या कर सकते हैं</p>
    <div class="grid">
      ${sections.map((s) => `<div class="card"><h2><span>${s.n}</span>${esc(s.title)}</h2><p class="hi">${esc(s.hi)}</p><ul>${features.filter((f) => f.section === s.id).map((f) => `<li><a href="#${f.id}">${esc(f.title)}</a><i>${pageOf[f.id]}</i></li>`).join('')}</ul></div>`).join('')}
    </div>
  </div>
  ${footer()}
</section>`

const closing = `<section class="page closing" id="end">
  <img class="logo" src="../../web/public/logo-white.svg" alt="DineX">
  <div class="copy">
    <h1>Ready to see it on your counter?</h1>
    <p class="hi">अपने काउंटर पर देखने के लिए तैयार?</p>
    <p class="lead">Try the test version today.</p>
    <p class="site">${SITE.replace('https://', '')}</p>
  </div>
  <footer class="foot light"><span>${esc(LEGAL)}</span><a href="#index">Index</a></footer>
</section>`

const css = fs.readFileSync(path.join(here, 'brochure.css'), 'utf8')
const html = `<!doctype html><html lang="en"><head><meta charset="utf-8"><title>DineX: features brochure</title><style>${css}</style></head><body>
${cover}${what}${indexPage}${order.map(featurePage).join('\n')}${closing}
</body></html>`
fs.writeFileSync(path.join(OUT, 'brochure.html'), html)

const CHROME = ['/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'].find((p) => fs.existsSync(p))
const browser = await puppeteer.launch({ executablePath: CHROME, headless: true, args: ['--no-first-run', '--allow-file-access-from-files'] })
try {
  const p = await browser.newPage()
  await p.setViewport({ width: 1920, height: 1080 })
  await p.goto('file://' + path.join(OUT, 'brochure.html'), { waitUntil: 'networkidle0' })
  await p.evaluate(() => document.fonts.ready)
  const pdf = path.resolve(here, '..', '..', 'DineX-Brochure.pdf')
  await p.pdf({ path: pdf, width: '1920px', height: '1080px', printBackground: true, preferCSSPageSize: true })
  const size = fs.statSync(pdf).size
  const missing = [...html.matchAll(/screenshot pending: ([\w-]+)/g)].map((m) => m[1])
  console.log(`built ${pdf}: ${total} pages, ${(size / 1048576).toFixed(1)} MB, ${missing.length} screenshot(s) pending${missing.length ? ' (' + [...new Set(missing)].join(', ') + ')' : ''}`)
  if (process.argv.includes('--pages')) {
    fs.mkdirSync(path.join(OUT, 'pages'), { recursive: true })
    const pages = await p.$$('section.page')
    for (let i = 0; i < pages.length; i++) await pages[i].screenshot({ path: path.join(OUT, 'pages', String(i + 1).padStart(2, '0') + '.png') })
    console.log(`wrote ${pages.length} page images to brochure/out/pages`)
  }
} finally { await browser.close() }
