// Bills of the outlet: date range, status filter, search; tap a bill for the full copy (items, GST, payments, print status).

import { useState } from 'preact/hooks'
import { api, qs } from '../../api'
import { date, dateTime, isoDay, money, pct, time } from '../../format'
import { useLive } from '../../live'
import type { BillBrief, BillDto } from '../../types'
import { Drawer, Empty, Field, Input, Loaded, PageHead, Select, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'

type Preset = 'today' | 'yesterday' | 'week' | 'month' | 'custom'

/** [from, to) in epoch ms for a preset (local days), or for a custom inclusive day range. */
function range(p: Preset, fromDay: string, toDay: string): [number, number] {
  const midnight = (d: Date) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime()
  const today = midnight(new Date())
  const DAY = 86_400_000
  const addDays = (ms: number, n: number) => { const d = new Date(ms); d.setDate(d.getDate() + n); return d.getTime() }
  switch (p) {
    case 'today': return [today, addDays(today, 1)]
    case 'yesterday': return [addDays(today, -1), today]
    case 'week': return [addDays(today, -6), addDays(today, 1)]
    case 'month': return [addDays(today, -29), addDays(today, 1)]
    case 'custom': {
      const f = fromDay ? new Date(fromDay + 'T00:00').getTime() : today
      const t = toDay ? addDays(new Date(toDay + 'T00:00').getTime(), 1) : addDays(today, 1)
      return [f, Math.max(t, f + DAY)]
    }
  }
}

const STATUS: [string, string][] = [['', 'All bills'], ['PAID', 'Paid'], ['UNPAID', 'Unpaid'], ['VOID', 'Void']]
const TYPES: Record<string, string> = { DINE_IN: 'Dine-in', TAKEAWAY: 'Takeaway', DELIVERY: 'Delivery', SWIGGY: 'Swiggy', ZOMATO: 'Zomato', EXPRESS: 'Express' }
export const typeLabel = (t: string) => TYPES[t] ?? t

export function StatusBadge({ s }: { s: string }) {
  const cls = s === 'PAID' ? 'ok' : s === 'VOID' ? 'bad' : 'run'
  return <span class={'badge ' + cls}>{s === 'PAID' ? 'Paid' : s === 'VOID' ? 'Void' : s === 'UNPAID' ? 'Unpaid' : s}</span>
}

export function BillsPage() {
  const o = useOutlet()
  const [preset, setPreset] = useState<Preset>('today')
  const [fromDay, setFromDay] = useState(isoDay(new Date()))
  const [toDay, setToDay] = useState(isoDay(new Date()))
  const [status, setStatus] = useState('')
  const [q, setQ] = useState('')
  const [search, setSearch] = useState('')
  const [open, setOpen] = useState<string | null>(null)
  const [from, to] = range(preset, fromDay, toDay)

  const load = useLoad(() => api.get<BillBrief[]>(`${o.base}/bills${qs({ from, to, status, q: search })}`), [o.base, from, to, status, search])
  useLive(o.live, ['bills'], load.reload)

  return (
    <div class="stack">
      <PageHead title="Bills" sub="Every bill made at this outlet, newest first." />
      <div class="card row">
        <div class="pill-row">
          {([['today', 'Today'], ['yesterday', 'Yesterday'], ['week', 'Last 7 days'], ['month', 'Last 30 days'], ['custom', 'Choose dates']] as [Preset, string][]).map(([k, l]) =>
            <button key={k} class={'pill' + (preset === k ? ' on' : '')} onClick={() => setPreset(k)}>{l}</button>)}
        </div>
        {preset === 'custom' && <>
          <Field label="From"><Input type="date" value={fromDay} onValue={setFromDay} max={toDay} /></Field>
          <Field label="To"><Input type="date" value={toDay} onValue={setToDay} min={fromDay} /></Field>
        </>}
        <Field label="Status"><Select value={status} onValue={setStatus} options={STATUS} label="Status" /></Field>
        <Field label="Search" class="grow">
          <Input value={q} onValue={setQ} placeholder="Bill no., customer name or mobile" onEnter={() => setSearch(q.trim())} maxLength={40} />
        </Field>
        <button class="btn ghost" style={{ alignSelf: 'flex-end' }} onClick={() => setSearch(q.trim())}>Search</button>
      </div>
      <Loaded load={load}>{(bills) => <BillTable bills={bills} onOpen={setOpen} />}</Loaded>
      {open && <BillModal base={o.base} billId={open} onClose={() => setOpen(null)} />}
    </div>
  )
}

function BillTable({ bills, onOpen }: { bills: BillBrief[]; onOpen: (id: string) => void }) {
  if (!bills.length) return <div class="card"><Empty>No bills in this period.</Empty></div>
  const live = bills.filter((b) => b.status !== 'VOID')
  const total = live.reduce((s, b) => s + b.total, 0)
  const paid = bills.filter((b) => b.status === 'PAID').reduce((s, b) => s + b.total, 0)
  const multiDay = new Set(bills.map((b) => date(b.createdAt))).size > 1
  return (
    <div class="stack">
      <div class="tiles">
        <div class="tile"><div class="k">Bills</div><div class="v">{live.length}</div></div>
        <div class="tile"><div class="k">Total (without void)</div><div class="v">{money(total)}</div></div>
        <div class="tile"><div class="k">Paid</div><div class="v">{money(paid)}</div></div>
        <div class="tile"><div class="k">Unpaid</div><div class="v">{money(total - paid)}</div></div>
      </div>
      <div class="card flush scroll">
        <table class="table">
          <thead><tr><th>Bill</th><th>Time</th><th>Type</th><th>Table</th><th>Customer</th><th class="right">Total</th><th>Paid by</th><th>Status</th></tr></thead>
          <tbody>
            {bills.map((b) => (
              <tr key={b.id} class={'click' + (b.status === 'VOID' ? ' off' : '')} onClick={() => onOpen(b.id)} tabIndex={0}
                onKeyDown={(e) => { if (e.key === 'Enter') onOpen(b.id) }}>
                <td><b>{b.label}</b></td>
                <td class="num">{multiDay ? dateTime(b.createdAt) : time(b.createdAt)}</td>
                <td>{typeLabel(b.type)}</td>
                <td>{b.table}</td>
                <td>{b.customer}</td>
                <td class="right num">{money(b.total)}</td>
                <td>{b.paidModes}</td>
                <td><StatusBadge s={b.status} />{b.offline && <> <span class="badge grey" title="Made while the counter was offline">Offline</span></>}</td>
              </tr>
            ))}
            <tr><td colSpan={5}><b>Total ({live.length} bills, without void)</b></td><td class="right num"><b>{money(total)}</b></td><td colSpan={2} /></tr>
          </tbody>
        </table>
        {bills.length >= 1000 && <p class="small muted" style={{ padding: '8px 12px' }}>Showing the newest 1,000 bills. Choose a shorter period to see the rest.</p>}
      </div>
    </div>
  )
}

const JOB: Record<string, [string, string]> = {
  WAITING: ['Waiting', 'run'], PRINTING: ['Printing', 'run'], PRINTED: ['Printed', 'ok'], FAILED: ['Failed', 'bad'],
  NO_PRINTER: ['No printer', 'bad'], CANCELLED: ['Cancelled', 'grey'],
}

export function BillModal({ base, billId, onClose }: { base: string; billId: string; onClose: () => void }) {
  const load = useLoad(() => api.get<BillDto>(`${base}/bills/${billId}`), [base, billId])
  return (
    <Drawer title="Bill" onClose={onClose} wide foot={<>
      <button class="btn ghost" onClick={onClose}>Close</button>
      <button class="btn" onClick={() => window.print()} disabled={!load.data}>Print</button>
    </>}>
      <Loaded load={load}>{(b) => <BillView b={b} />}</Loaded>
    </Drawer>
  )
}

function BillView({ b }: { b: BillDto }) {
  const r = (label: string, v: number, strong = false) => v === 0 && !strong ? null : (
    <div class="sum" style={strong ? { fontWeight: 800, fontSize: 18 } : undefined}><span>{label}</span><span class="num">{money(v)}</span></div>
  )
  const total = b.brief.total
  return (
    <div class="stack">
      <div class="row">
        <h2 class="grow" style={{ margin: 0 }}>{b.brief.label}</h2>
        <StatusBadge s={b.brief.status} />
        {b.brief.offline && <span class="badge grey">Offline bill</span>}
      </div>
      <div class="small muted">
        {dateTime(b.brief.createdAt)} · {typeLabel(b.brief.type)}{b.brief.table && ` · ${b.brief.table}`}
        {b.brief.customer && ` · ${b.brief.customer}`}{b.customerPhone && ` (${b.customerPhone})`}{b.customerGstin && ` · GSTIN ${b.customerGstin}`}
      </div>
      {b.voidReason && <div class="err">Void: {b.voidReason}</div>}
      <table class="table">
        <thead><tr><th>Item</th><th class="right">Qty</th><th class="right">Rate</th><th class="right">Amount</th></tr></thead>
        <tbody>
          {b.lines.map((l, i) => (
            <tr key={i}>
              <td>{l.name}{l.isNc && <> <span class="badge grey">NC</span></>}
                {l.nameHi && <div class="small muted hi">{l.nameHi}</div>}
                {l.detail && <div class="small muted">{l.detail}</div>}</td>
              <td class="right num">{l.qty}</td>
              <td class="right num">{money(l.rate)}</td>
              <td class="right num">{l.isNc ? 'NC' : money(l.amount)}</td>
            </tr>
          ))}
        </tbody>
      </table>
      <div class="stack" style={{ gap: 4, maxWidth: 380, marginLeft: 'auto', width: '100%' }}>
        {r('Items', b.itemsGross, true)}
        {b.charges.map((c, i) => <div key={i} class="sum"><span>{c.label}</span><span class="num">{money(c.amount)}</span></div>)}
        {b.discount !== 0 && <div class="sum"><span>Discount{b.discountLabel && ` (${b.discountLabel})`}</span><span class="num">−{money(b.discount)}</span></div>}
        {r('Taxable value', b.taxable)}
        {r('CGST', b.cgst)}
        {r('SGST', b.sgst)}
        {r('IGST', b.igst)}
        {r('Round off', b.roundOff)}
        {r('Total', total, true)}
        {b.ncValue > 0 && <div class="sum small muted"><span>Free (NC) items value</span><span class="num">{money(b.ncValue)}</span></div>}
      </div>
      {b.taxRows.length > 0 && (
        <table class="table small">
          <thead><tr><th>GST rate</th><th class="right">Taxable</th><th class="right">CGST</th><th class="right">SGST</th><th class="right">IGST</th></tr></thead>
          <tbody>{b.taxRows.map((t) => <tr key={t.taxBps}><td>{pct(t.taxBps)}</td><td class="right num">{money(t.taxable)}</td>
            <td class="right num">{money(t.cgst)}</td><td class="right num">{money(t.sgst)}</td><td class="right num">{money(t.igst)}</td></tr>)}</tbody>
        </table>
      )}
      <div>
        <h3>Payments</h3>
        {b.payments.length === 0 ? <p class="muted">Not paid yet.</p> : (
          <table class="table"><tbody>{b.payments.map((p, i) => (
            <tr key={i}><td>{p.mode}</td><td>{p.reference}</td><td class="num">{dateTime(p.at)}</td><td class="right num">{money(p.amount)}</td></tr>
          ))}</tbody></table>
        )}
      </div>
      {b.print.length > 0 && (
        <div class="no-print">
          <h3>Printing</h3>
          {b.print.map((j) => {
            const [label, cls] = JOB[j.status] ?? [j.status, 'grey']
            return (
              <div key={j.id} class="row small">
                <span>{j.title}</span><span class="muted">{j.printer}</span>
                <span class={'badge ' + (j.late ? 'bad' : cls)}>{j.late ? 'Printer offline' : label}</span>
                {j.error && <span class="muted">{j.error}</span>}
                <span class="grow" /><span class="muted num">{time(j.createdAt)}</span>
              </div>
            )
          })}
        </div>
      )}
    </div>
  )
}
