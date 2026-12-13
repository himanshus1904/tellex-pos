/*
 * Tables with three or more columns become stacked cards on phones, so nothing scrolls sideways or gets cut off
 * (the card layout itself is CSS, in components.css). CSS cannot read a column's heading, so each cell is given it as
 * data-label here. The card's title is the column that names the row (Name, Item, Customer ...). Tables opt out with the
 * class "keep"; wide reports (report-table) and the AI answer tables keep scrolling instead, because their numbers only
 * make sense side by side. Table roles are set explicitly because a table laid out as cards loses them in some browsers.
 */
const SKIP = '.report-table, .ai-table, .keep'
const TITLE = /^(name|item|customer|device|person|staff|restaurant|kitchen|printer|table|bill|order|voucher|head|what|template|event|platform|section|area|cycle|file|business)/i

/** A row that opens something when clicked is reachable and usable from the keyboard too (Tab to it, Enter or Space). */
function rowsByKeyboard(t: HTMLTableElement) {
  for (const tr of Array.from(t.rows)) if (tr.classList.contains('click') && !tr.hasAttribute('tabindex')) tr.setAttribute('tabindex', '0')
}

function prepare(t: HTMLTableElement) {
  rowsByKeyboard(t)
  if (t.matches(SKIP)) return
  const heads = t.tHead?.rows[0]?.cells
  if (!heads || heads.length < 3) return
  const labels: string[] = []
  for (const th of Array.from(heads)) for (let i = 0; i < (th.colSpan || 1); i++) labels.push((th.textContent ?? '').trim())
  let title = labels.findIndex((l, i) => l && TITLE.test(l) && !heads[i]?.classList.contains('num'))
  if (title < 0) title = labels.findIndex((l, i) => l && !heads[i]?.classList.contains('num'))
  t.setAttribute('data-rt', '')
  t.setAttribute('role', 'table')
  for (const tr of Array.from(t.rows)) {
    tr.setAttribute('role', 'row')
    let col = 0
    for (const c of Array.from(tr.cells)) {
      if (c.tagName === 'TH') c.setAttribute('role', 'columnheader')
      else {
        c.setAttribute('role', 'cell')
        c.setAttribute('data-label', (c.colSpan || 1) > 1 ? '' : labels[col] ?? '')
        c.classList.toggle('rt-title', col === title)
      }
      col += c.colSpan || 1
    }
  }
}

export function responsiveTables(root: Document = document) {
  const todo = new Set<HTMLTableElement>()
  let frame = 0
  const run = () => { frame = 0; todo.forEach(prepare); todo.clear() }
  const queue = (n: Node) => {
    const el = n instanceof Element ? n : n.parentElement
    if (!el) return
    const t = el.closest('table.table'); if (t) todo.add(t as HTMLTableElement)
    el.querySelectorAll('table.table').forEach((x) => todo.add(x as HTMLTableElement))
    if (todo.size && !frame) frame = requestAnimationFrame(run)
  }
  root.addEventListener('keydown', (e) => {
    const tr = e.target instanceof HTMLTableRowElement ? e.target : null
    if (tr && tr.classList.contains('click') && (e.key === 'Enter' || e.key === ' ')) { e.preventDefault(); tr.click() }
  })
  new MutationObserver((ms) => { for (const m of ms) { m.addedNodes.forEach(queue); if (m.type === 'characterData') queue(m.target) } })
    .observe(root.body, { childList: true, subtree: true, characterData: true })
  queue(root.body)
}
