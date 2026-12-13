// Bill an order (with an optional discount, which may need a manager) and take payment in one or more modes.
// The payment carries one request id per attempt, so a retry after a dropped connection never charges twice.

import { useEffect, useRef, useState } from 'preact/hooks'
import { api, requestId } from '../../api'
import { money, parsePct } from '../../format'
import type { BillDto, Customer, Discount, OrderDto, Preview } from '../../types'
import { ErrorBox, Field, Input, Invalid, Modal, MoneyInput, Select, toast, useAction, useLoad } from '../../ui/kit'
import { withApproval } from './device'

const MODES: [string, string][] = [['CASH', 'Cash'], ['UPI', 'UPI'], ['CARD', 'Card'], ['CREDIT', 'Credit (customer account)'], ['WALLET', 'Wallet']]
interface PayRow { mode: string; amount: number | null; reference: string; customer: Customer | null }

export function PayFlow({ order, onClose, onPaid }: { order: OrderDto; onClose: () => void; onPaid: () => void }) {
  const [billId, setBillId] = useState<string | null>(order.order.billId)
  return billId
    ? <PayBill billId={billId} onClose={onClose} onPaid={onPaid} />
    : <MakeBill order={order} onClose={onClose} onBilled={setBillId} />
}

function MakeBill({ order, onClose, onBilled }: { order: OrderDto; onClose: () => void; onBilled: (id: string) => void }) {
  const [kind, setKind] = useState<'NONE' | 'PERCENT' | 'FLAT'>('NONE')
  const [pctText, setPctText] = useState('')
  const [flat, setFlat] = useState<number | null>(null)
  const [reason, setReason] = useState('')
  const discount: Discount | null | 'bad' = kind === 'NONE' ? null
    : kind === 'PERCENT' ? ((p) => p === null || p === 0 ? 'bad' : { kind: 'PERCENT' as const, value: p })(parsePct(pctText))
    : flat === null || flat === 0 ? 'bad' : { kind: 'FLAT', value: flat }
  const disc = discount === 'bad' ? null : discount
  const preview = useLoad(() => api.post<Preview>('/v1/pos/bills/preview', { orderIds: [order.order.id], discount: disc }), [JSON.stringify(disc)])
  const a = useAction()
  const make = () => a.run(async () => {
    if (discount === 'bad') throw new Invalid('Enter the discount.', 'छूट लिखें।')
    if (disc && !reason.trim()) throw new Invalid('Enter a reason for the discount.', 'छूट का कारण लिखें।')
    const r = await withApproval((approval) => api.post<{ id: string }>('/v1/pos/bills', {
      orderIds: [order.order.id], discount: disc, discountReason: reason.trim(), approval, print: true,
      versions: { [order.order.id]: order.order.version },
    }))
    if (r) onBilled(r.id)
  })
  const p = preview.data
  return (
    <Modal title={`Bill · #${order.order.no}`} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Back</button>
      <button class="btn ok" disabled={a.busy || !p || preview.loading} onClick={() => void make()}>Make bill {p ? '· ' + money(p.total) : ''}</button>
    </>}>
      <div class="row">
        <Select value={kind} onValue={setKind} label="Discount" options={[['NONE', 'No discount'], ['PERCENT', 'Discount %'], ['FLAT', 'Discount ₹']]} />
        {kind === 'PERCENT' && <Input value={pctText} onValue={setPctText} inputMode="decimal" placeholder="10" />}
        {kind === 'FLAT' && <MoneyInput paise={flat} onPaise={setFlat} />}
      </div>
      {kind !== 'NONE' && <Field label="Reason for discount"><Input value={reason} onValue={setReason} maxLength={100} /></Field>}
      {preview.error ? <ErrorBox error={preview.error} /> : null}
      {p && <Totals lines={p.lines.map((l) => ({ name: l.name + (l.detail ? ' (' + l.detail + ')' : ''), qty: l.qty, amount: l.amount, nc: l.isNc }))}
        rows={[
          ['Items', p.itemsGross], ...p.charges.map((c) => [c.label, c.amount] as [string, number]),
          ...(p.discount ? [['Discount', -p.discount] as [string, number]] : []),
          ['Taxable', p.taxable], ...(p.igst ? [['IGST', p.igst] as [string, number]] : [['CGST', p.cgst], ['SGST', p.sgst]] as [string, number][]),
          ...(p.roundOff ? [['Round off', p.roundOff] as [string, number]] : []),
        ]} total={p.total} />}
      {p && p.unsentCount > 0 && <div class="warn">{p.unsentCount} item(s) not sent to the kitchen are not on the bill.</div>}
      <ErrorBox error={a.error} />
    </Modal>
  )
}

function Totals({ lines, rows, total }: { lines: { name: string; qty: number; amount: number; nc: boolean }[]; rows: [string, number][]; total: number }) {
  return (
    <div class="stack" style={{ gap: 4 }}>
      {lines.map((l, i) => <div key={i} class="sum small"><span>{l.qty} × {l.name}{l.nc ? ' · NC' : ''}</span><span class="num">{money(l.amount)}</span></div>)}
      <hr style={{ border: 0, borderTop: '1px solid var(--line)', width: '100%' }} />
      {rows.map(([k, v]) => <div key={k} class="sum small muted"><span>{k}</span><span class="num">{money(v)}</span></div>)}
      <div class="sum total"><span>Total</span><span class="num">{money(total)}</span></div>
    </div>
  )
}

export function PayBill({ billId, onClose, onPaid }: { billId: string; onClose: () => void; onPaid: () => void }) {
  const bill = useLoad(() => api.get<BillDto>(`/v1/pos/bills/${billId}`), [billId])
  const [rows, setRows] = useState<PayRow[]>([])
  const [given, setGiven] = useState<number | null>(null)
  const rid = useRef<string | null>(null)
  const a = useAction()
  const total = bill.data?.brief.total ?? 0
  useEffect(() => { if (bill.data && rows.length === 0) setRows([{ mode: 'CASH', amount: bill.data.brief.total, reference: '', customer: null }]) }, [bill.data]) // eslint-disable-line react-hooks/exhaustive-deps
  const sum = rows.reduce((s, r) => s + (r.amount ?? 0), 0)
  const set = (i: number, r: Partial<PayRow>) => { rid.current = null; setRows(rows.map((x, n) => n === i ? { ...x, ...r } : x)) }
  const cash = rows.filter((r) => r.mode === 'CASH').reduce((s, r) => s + (r.amount ?? 0), 0)

  const pay = () => a.run(async () => {
    if (rows.some((r) => !r.amount)) throw new Invalid('Enter every amount.', 'हर राशि लिखें।')
    if (sum !== total) throw new Invalid(`Payments add up to ${money(sum)}; the bill is ${money(total)}.`, `भुगतान का जोड़ ${money(sum)} है, बिल ${money(total)} का है।`)
    if (rows.some((r) => (r.mode === 'CREDIT' || r.mode === 'WALLET') && !r.customer)) throw new Invalid('Choose the customer for credit or wallet.', 'उधार या वॉलेट के लिए ग्राहक चुनें।')
    rid.current ??= requestId()
    const id = rid.current
    const r = await withApproval((approval) => api.post(`/v1/pos/bills/${billId}/settle`, {
      requestId: id, approval,
      payments: rows.map((x) => ({ mode: x.mode, amount: x.amount, reference: x.reference.trim(), customerId: x.customer?.id ?? null })),
    }))
    if (r) { toast('Paid'); onPaid() }
  })

  const b = bill.data
  return (
    <Modal title={b ? `Pay · ${b.brief.label}` : 'Pay'} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Later</button>
      <button class="btn ok big" disabled={a.busy || !b || b.brief.status !== 'UNPAID'} onClick={() => void pay()}>Paid {money(total)}</button>
    </>}>
      {bill.error ? <ErrorBox error={bill.error} /> : null}
      {b && b.brief.status !== 'UNPAID' && <div class="okmsg">This bill is {b.brief.status.toLowerCase()}.</div>}
      {b && <div class="sum total"><span>To pay</span><span class="num">{money(total)}</span></div>}
      {rows.map((r, i) => (
        <div key={i} class="card stack" style={{ padding: 10 }}>
          <div class="row">
            <Select value={r.mode} onValue={(m) => set(i, { mode: m, customer: null })} options={MODES} label="Mode" />
            <div class="grow"><MoneyInput paise={r.amount} onPaise={(p) => set(i, { amount: p })} /></div>
            {rows.length > 1 && <button class="link danger" onClick={() => { rid.current = null; setRows(rows.filter((_, n) => n !== i)) }}>Remove</button>}
          </div>
          {(r.mode === 'UPI' || r.mode === 'CARD') && <Input value={r.reference} onValue={(v) => set(i, { reference: v })} placeholder={r.mode === 'UPI' ? 'UPI ref / UTR (optional)' : 'Card slip no. (optional)'} maxLength={60} />}
          {(r.mode === 'CREDIT' || r.mode === 'WALLET') && <CustomerPick value={r.customer} onPick={(c) => set(i, { customer: c })} mode={r.mode} />}
        </div>
      ))}
      <div class="row">
        <button class="btn ghost small" onClick={() => { rid.current = null; setRows([...rows, { mode: 'UPI', amount: Math.max(0, total - sum) || null, reference: '', customer: null }]) }}>Split payment</button>
        <span class="grow" />
        {sum !== total && <span class="badge bad">{sum > total ? 'More' : 'Less'} by {money(Math.abs(total - sum))}</span>}
      </div>
      {cash > 0 && (
        <div class="row">
          <Field label="Cash given" class="grow"><MoneyInput paise={given} onPaise={setGiven} /></Field>
          {given !== null && given >= cash && <div class="tile"><div class="k">Return</div><div class="v">{money(given - cash)}</div></div>}
        </div>
      )}
      <ErrorBox error={a.error} />
    </Modal>
  )
}

function CustomerPick({ value, onPick, mode }: { value: Customer | null; onPick: (c: Customer | null) => void; mode: string }) {
  const [q, setQ] = useState('')
  const [list, setList] = useState<Customer[]>([])
  useEffect(() => {
    if (q.trim().length < 2) { setList([]); return }
    const t = window.setTimeout(() => { api.get<Customer[]>('/v1/pos/customers?q=' + encodeURIComponent(q.trim())).then(setList, () => setList([])) }, 250)
    return () => window.clearTimeout(t)
  }, [q])
  if (value) return (
    <div class="row small">
      <b>{value.name}</b><span class="muted">{value.phone}</span>
      <span class="muted">{mode === 'WALLET' ? 'wallet ' + money(value.wallet) : 'due ' + money(value.outstanding) + (value.creditLimit ? ' / limit ' + money(value.creditLimit) : '')}</span>
      <button class="link" onClick={() => onPick(null)}>Change</button>
    </div>
  )
  return (
    <div class="stack" style={{ gap: 4 }}>
      <Input value={q} onValue={setQ} placeholder="Customer name or phone" />
      {list.map((c) => (
        <button key={c.id} class="btn ghost small" style={{ justifyContent: 'space-between' }} disabled={mode === 'CREDIT' && !c.isCredit} onClick={() => onPick(c)}>
          <span>{c.name} · {c.phone}</span>
          <span class="muted">{mode === 'WALLET' ? money(c.wallet) : c.isCredit ? 'due ' + money(c.outstanding) : 'no credit'}</span>
        </button>
      ))}
    </div>
  )
}

