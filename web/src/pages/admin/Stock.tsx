// Stock of items with stock tracking on (set per item in Menu). Sales take stock out automatically when billed.

import { useState } from 'preact/hooks'
import { api } from '../../api'
import { dateTime } from '../../format'
import { useLive } from '../../live'
import type { StockRow, StockTxn } from '../../types'
import { Empty, ErrorBox, Field, Input, Invalid, Loaded, Modal, PageHead, Tabs, toast, useAction, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'

type Kind = 'IN' | 'OUT' | 'ADJUST'
const TYPE_LABEL: Record<string, string> = { IN: 'Stock in', OUT: 'Stock out', ADJUST: 'Count correction', SALE: 'Sold', SALE_REVERSAL: 'Bill void' }

export function StockPage() {
  const o = useOutlet()
  const canEdit = ['OWNER', 'MANAGER', 'ACCOUNTANT'].includes(o.role)
  const [q, setQ] = useState('')
  const [lowOnly, setLowOnly] = useState(false)
  const [open, setOpen] = useState<StockRow | null>(null)
  const load = useLoad(() => api.get<StockRow[]>(`${o.base}/stock`), [o.base])
  useLive(o.live, ['stock', 'menu', 'bills'], load.reload)
  const isLow = (r: StockRow) => r.qty <= r.lowAlert

  return (
    <div class="stack">
      <PageHead title="Stock" sub="Items with stock tracking turned on (Menu → item). Billing takes sold quantity out automatically." />
      <Loaded load={load}>{(rows) => {
        if (!rows.length) return <div class="card"><Empty>No item tracks stock yet. Turn on “Track stock” for an item in Menu.</Empty></div>
        const low = rows.filter(isLow)
        const t = q.trim().toLowerCase()
        const shown = rows.filter((r) => (!lowOnly || isLow(r)) && (!t || r.name.toLowerCase().includes(t) || r.code.toLowerCase().includes(t) || r.category.toLowerCase().includes(t)))
        return (
          <div class="stack">
            <div class="row">
              <Tabs tabs={[['all', `All (${rows.length})`], ['low', `Low stock (${low.length})`]]} on={lowOnly ? 'low' : 'all'} set={(k) => setLowOnly(k === 'low')} />
              <span class="grow" />
              <div style={{ minWidth: 240 }}><Input value={q} onValue={setQ} placeholder="Search item, code or category" /></div>
            </div>
            <div class="card flush scroll">
              <table class="table">
                <thead><tr><th>Code</th><th>Item</th><th>Category</th><th class="right">In stock</th><th class="right">Alert at</th><th /></tr></thead>
                <tbody>
                  {shown.map((r) => (
                    <tr key={r.itemId} class="click" onClick={() => setOpen(r)} tabIndex={0} onKeyDown={(e) => { if (e.key === 'Enter') setOpen(r) }}>
                      <td class="mono">{r.code}</td>
                      <td>{r.name}{!r.available && <> <span class="badge grey">Out of stock</span></>}</td>
                      <td>{r.category}</td>
                      <td class="right num"><b style={isLow(r) ? { color: 'var(--danger)' } : undefined}>{r.qty}</b></td>
                      <td class="right num muted">{r.lowAlert || '—'}</td>
                      <td>{isLow(r) && <span class="badge bad">Low</span>}</td>
                    </tr>
                  ))}
                  {!shown.length && <tr><td colSpan={6} class="muted">Nothing matches.</td></tr>}
                </tbody>
              </table>
            </div>
          </div>
        )
      }}</Loaded>
      {open && <ItemStock row={load.data?.find((r) => r.itemId === open.itemId) ?? open} canEdit={canEdit} onClose={() => setOpen(null)} onChanged={load.reload} />}
    </div>
  )
}

function ItemStock({ row, canEdit, onClose, onChanged }: { row: StockRow; canEdit: boolean; onClose: () => void; onChanged: () => void }) {
  const o = useOutlet()
  const hist = useLoad(() => api.get<StockTxn[]>(`${o.base}/stock/${row.itemId}`), [o.base, row.itemId])
  const [kind, setKind] = useState<Kind>('IN')
  const [qty, setQty] = useState('')
  const [reason, setReason] = useState('')
  const a = useAction()
  const n = /^\d{1,7}$/.test(qty.trim()) ? Number(qty.trim()) : null
  // what is sent: IN adds, OUT removes, a count correction sends the difference from the counted quantity
  const change = n === null ? null : kind === 'IN' ? n : kind === 'OUT' ? -n : n - row.qty

  const save = () => a.run(async () => {
    if (n === null || (kind !== 'ADJUST' && n === 0)) throw new Invalid('Enter a valid quantity.', 'सही मात्रा लिखें।')
    if (change === 0) throw new Invalid('The count is the same as the stock. Nothing to change.')
    if (kind !== 'IN' && !reason.trim()) throw new Invalid('Enter the reason.', 'कारण लिखें।')
    await api.post(`${o.base}/stock`, { itemId: row.itemId, qty: change, type: kind, reason: reason.trim() })
    toast('Stock updated')
    setQty(''); setReason('')
    hist.reload(); onChanged()
  })

  return (
    <Modal title={`${row.name} (${row.code})`} onClose={onClose} wide>
      <div class="tiles">
        <div class="tile"><div class="k">In stock</div><div class="v">{row.qty}</div></div>
        <div class="tile"><div class="k">Low stock alert at</div><div class="v">{row.lowAlert || '—'}</div></div>
      </div>
      {canEdit && (
        <div class="card stack" style={{ background: 'var(--paper)' }}>
          <div class="pill-row">
            {(['IN', 'OUT', 'ADJUST'] as Kind[]).map((k) => <button key={k} class={'pill' + (kind === k ? ' on' : '')} onClick={() => setKind(k)}>{TYPE_LABEL[k]}</button>)}
          </div>
          <p class="small muted">
            {kind === 'IN' && 'Stock received (purchase, made in the kitchen). The quantity is added.'}
            {kind === 'OUT' && 'Stock gone without a sale (wastage, staff meal, damaged). The quantity is taken out. A reason is needed.'}
            {kind === 'ADJUST' && 'Enter the quantity you counted. The difference is recorded as a correction. A reason is needed.'}
          </p>
          <div class="grid3">
            <Field label={kind === 'ADJUST' ? 'Counted quantity' : 'Quantity'}><Input value={qty} onValue={(v) => setQty(v.replace(/\D/g, ''))} inputMode="numeric" maxLength={7} /></Field>
            <Field label={kind === 'IN' ? 'Note (optional)' : 'Reason'}><Input value={reason} onValue={setReason} maxLength={120} /></Field>
          </div>
          {change !== null && change !== 0 && <p class="small">Stock will be {row.qty} {change > 0 ? '+' : '−'} {Math.abs(change)} = <b>{row.qty + change}</b></p>}
          <ErrorBox error={a.error} />
          <div><button class="btn" disabled={a.busy || n === null} onClick={() => void save()}>Save</button></div>
        </div>
      )}
      <h3>History</h3>
      <Loaded load={hist}>{(rows) => !rows.length ? <p class="muted">No entries yet.</p> : (
        <div class="scroll" style={{ maxHeight: 320 }}>
          <table class="table small">
            <thead><tr><th>When</th><th>Entry</th><th class="right">Qty</th><th>Reason</th><th>By</th></tr></thead>
            <tbody>{rows.map((t, i) => (
              <tr key={i}><td class="num">{dateTime(t.at)}</td><td>{TYPE_LABEL[t.type] ?? t.type}</td>
                <td class="right num">{t.qty > 0 ? '+' + t.qty : t.qty}</td><td>{t.reason}</td><td>{t.by}</td></tr>
            ))}</tbody>
          </table>
        </div>
      )}</Loaded>
    </Modal>
  )
}
