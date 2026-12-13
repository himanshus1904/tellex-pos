// Expense vouchers (gapless numbers per outlet) and expense heads. Corrections post reversing ledger entries on the
// voucher's own day, so today's cash drawer is not disturbed.

import { useState } from 'preact/hooks'
import { api, qs, requestId } from '../../api'
import { date, dateTime, isoDay, money } from '../../format'
import { useLive } from '../../live'
import type { ExpenseHead, Voucher } from '../../types'
import { act, Check, type Load, confirmDialog, Empty, ErrorBox, Field, Input, Invalid, Loaded, Modal, MoneyInput, PageHead, Select, Tabs, toast, useAction, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'

const MODES: [string, string][] = [['CASH', 'Cash'], ['UPI', 'UPI'], ['CARD', 'Card']]
type Preset = 'month' | 'lastMonth' | 'week' | 'custom'

function range(p: Preset, fromDay: string, toDay: string): [number, number] {
  const now = new Date()
  const day = (y: number, m: number, d: number) => new Date(y, m, d).getTime()
  const today = day(now.getFullYear(), now.getMonth(), now.getDate())
  const tomorrow = day(now.getFullYear(), now.getMonth(), now.getDate() + 1)
  switch (p) {
    case 'month': return [day(now.getFullYear(), now.getMonth(), 1), tomorrow]
    case 'lastMonth': return [day(now.getFullYear(), now.getMonth() - 1, 1), day(now.getFullYear(), now.getMonth(), 1)]
    case 'week': return [day(now.getFullYear(), now.getMonth(), now.getDate() - 6), tomorrow]
    case 'custom': {
      const f = fromDay ? new Date(fromDay + 'T00:00').getTime() : today
      const t = toDay ? new Date(toDay + 'T00:00') : new Date(today)
      t.setDate(t.getDate() + 1)
      return [f, Math.max(t.getTime(), f + 86_400_000)]
    }
  }
}

/** "yyyy-mm-ddThh:mm" in local time, for <input type=datetime-local>. */
const localDT = (ms: number) => { const d = new Date(ms); return isoDay(d) + 'T' + String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0') }

export function ExpensesPage() {
  const o = useOutlet()
  const canEdit = ['OWNER', 'MANAGER', 'ACCOUNTANT'].includes(o.role)
  const [tab, setTab] = useState<'vouchers' | 'heads'>('vouchers')
  const heads = useLoad(() => api.get<ExpenseHead[]>(`${o.base}/expense-heads`), [o.base])
  return (
    <div class="stack">
      <PageHead title="Expenses" sub="Money paid out of the outlet: rent, vegetables, salaries, gas. Each voucher gets the next number." />
      <Tabs tabs={[['vouchers', 'Vouchers'], ['heads', 'Expense heads']]} on={tab} set={setTab} />
      {tab === 'vouchers' ? <Vouchers heads={heads.data ?? []} canEdit={canEdit} /> : <Heads load={heads} canEdit={canEdit} />}
    </div>
  )
}

function Vouchers({ heads, canEdit }: { heads: ExpenseHead[]; canEdit: boolean }) {
  const o = useOutlet()
  const [preset, setPreset] = useState<Preset>('month')
  const [fromDay, setFromDay] = useState(isoDay(new Date()))
  const [toDay, setToDay] = useState(isoDay(new Date()))
  const [deleted, setDeleted] = useState(false)
  const [edit, setEdit] = useState<Voucher | 'new' | null>(null)
  const [from, to] = range(preset, fromDay, toDay)
  const load = useLoad(() => api.get<Voucher[]>(`${o.base}/expenses${qs({ from, to, deleted: deleted ? 1 : undefined })}`), [o.base, from, to, deleted])
  useLive(o.live, ['expenses'], load.reload)

  const remove = async (v: Voucher) => {
    if (!await confirmDialog(`Delete voucher ${v.no}?`, <p>{money(v.amount)} for {v.head}. The amount is taken back out of the accounts on {date(v.createdAt)}. The voucher number stays used.</p>, 'Delete')) return
    await act(() => api.del(`${o.base}/expenses/${v.id}`), 'Voucher deleted')
  }
  const print = (v: Voucher) => act(() => api.post(`${o.base}/expenses/${v.id}/print`), 'Sent to the bill printer')

  return (
    <div class="stack">
      <div class="card row">
        <div class="pill-row">
          {([['month', 'This month'], ['lastMonth', 'Last month'], ['week', 'Last 7 days'], ['custom', 'Choose dates']] as [Preset, string][]).map(([k, l]) =>
            <button key={k} class={'pill' + (preset === k ? ' on' : '')} onClick={() => setPreset(k)}>{l}</button>)}
        </div>
        {preset === 'custom' && <>
          <Field label="From"><Input type="date" value={fromDay} onValue={setFromDay} max={toDay} /></Field>
          <Field label="To"><Input type="date" value={toDay} onValue={setToDay} min={fromDay} /></Field>
        </>}
        <Check checked={deleted} onChange={setDeleted}>Show deleted</Check>
        <span class="grow" />
        {canEdit && <button class="btn" disabled={!heads.some((h) => h.active)} onClick={() => setEdit('new')}>Add expense</button>}
      </div>
      {canEdit && heads.length > 0 && !heads.some((h) => h.active) && <div class="warn">Add an expense head first (tab “Expense heads”).</div>}
      <Loaded load={load}>{(list) => {
        if (!list.length) return <div class="card"><Empty>No expenses in this period.</Empty></div>
        const live = list.filter((v) => !v.deleted)
        const byHead = new Map<string, number>()
        for (const v of live) byHead.set(v.head, (byHead.get(v.head) ?? 0) + v.amount)
        const total = live.reduce((s, v) => s + v.amount, 0)
        return (
          <div class="stack">
            <div class="tiles">
              <div class="tile"><div class="k">Total</div><div class="v">{money(total)}</div></div>
              {[...byHead.entries()].sort((a, b) => b[1] - a[1]).slice(0, 7).map(([h, amt]) => <div key={h} class="tile"><div class="k">{h}</div><div class="v">{money(amt)}</div></div>)}
            </div>
            <div class="card flush scroll">
              <table class="table">
                <thead><tr><th>No.</th><th>Date</th><th>Head</th><th>Paid to</th><th>Mode</th><th class="right">Amount</th><th>By</th><th /></tr></thead>
                <tbody>
                  {list.map((v) => (
                    <tr key={v.id} class={v.deleted ? 'off' : ''}>
                      <td class="tab">{v.no}</td>
                      <td class="tab">{dateTime(v.spentAt)}</td>
                      <td>{v.head}{v.note && <div class="small muted">{v.note}</div>}</td>
                      <td>{v.paidTo}</td>
                      <td>{v.mode}</td>
                      <td class="right num">{money(v.amount)}</td>
                      <td class="small">{v.by}</td>
                      <td class="right">{v.deleted ? <span class="badge grey">Deleted</span> : (
                        <div class="row" style={{ justifyContent: 'flex-end', gap: 6 }}>
                          <button class="btn small ghost" onClick={() => void print(v)}>Print</button>
                          {canEdit && <button class="btn small ghost" onClick={() => setEdit(v)}>Edit</button>}
                          {canEdit && <button class="btn small danger ghost" onClick={() => void remove(v)}>Delete</button>}
                        </div>
                      )}</td>
                    </tr>
                  ))}
                  <tr><td colSpan={5}><b>Total ({live.length})</b></td><td class="right num"><b>{money(total)}</b></td><td colSpan={2} /></tr>
                </tbody>
              </table>
            </div>
          </div>
        )
      }}</Loaded>
      {edit && <VoucherForm v={edit === 'new' ? null : edit} heads={heads} onClose={() => setEdit(null)} onSaved={() => { setEdit(null); load.reload() }} />}
    </div>
  )
}

function VoucherForm({ v, heads, onClose, onSaved }: { v: Voucher | null; heads: ExpenseHead[]; onClose: () => void; onSaved: () => void }) {
  const o = useOutlet()
  const choices = heads.filter((h) => h.active || h.id === v?.headId)
  const [headId, setHeadId] = useState(v?.headId ?? choices[0]?.id ?? '')
  const [when, setWhen] = useState(localDT(v?.spentAt ?? Date.now()))
  const [amount, setAmount] = useState<number | null>(v?.amount ?? null)
  const [mode, setMode] = useState(v?.mode ?? 'CASH')
  const [paidTo, setPaidTo] = useState(v?.paidTo ?? '')
  const [note, setNote] = useState(v?.note ?? '')
  const [rid] = useState(requestId)
  const a = useAction()

  const save = () => a.run(async () => {
    if (!headId) throw new Invalid('Choose expense head.', 'खर्च का प्रकार चुनें।')
    if (!amount || amount <= 0) throw new Invalid('Enter a valid amount.', 'सही राशि लिखें।')
    const spentAt = new Date(when).getTime()
    if (!Number.isFinite(spentAt)) throw new Invalid('Choose the date.', 'तारीख़ चुनें।')
    const expense = { headId, spentAt, amount, mode, paidTo: paidTo.trim(), note: note.trim() }
    if (v) await api.put(`${o.base}/expenses/${v.id}`, { expense })
    else await api.post(`${o.base}/expenses`, { expense, requestId: rid })
    toast(v ? 'Voucher saved' : 'Expense added')
    onSaved()
  })

  return (
    <Modal title={v ? `Edit voucher ${v.no}` : 'Add expense'} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button>
    </>}>
      <div class="grid2">
        <Field label="Expense head"><Select value={headId} onValue={setHeadId} options={choices.map((h) => [h.id, h.name] as [string, string])} label="Expense head" /></Field>
        <Field label="Amount (₹)"><MoneyInput paise={amount} onPaise={setAmount} autoFocus={!v} /></Field>
        <Field label="Date and time"><Input type="datetime-local" value={when} onValue={setWhen} max={localDT(Date.now() + 86_400_000)} /></Field>
        <Field label="Paid by"><Select value={mode} onValue={setMode} options={MODES} label="Paid by" /></Field>
      </div>
      <Field label="Paid to"><Input value={paidTo} onValue={setPaidTo} maxLength={60} placeholder="Shop or person" /></Field>
      <Field label="Note"><Input value={note} onValue={setNote} maxLength={200} /></Field>
      {v && <p class="small muted">The change is recorded in the accounts on the voucher's own day ({date(v.createdAt)}).</p>}
      <ErrorBox error={a.error} />
    </Modal>
  )
}

function Heads({ load, canEdit }: { load: Load<ExpenseHead[]>; canEdit: boolean }) {
  const o = useOutlet()
  const [name, setName] = useState('')
  const [rename, setRename] = useState<ExpenseHead | null>(null)
  const a = useAction()
  const add = () => a.run(async () => {
    if (!name.trim()) throw new Invalid('Enter expense head name.', 'खर्च का नाम लिखें।')
    await api.post(`${o.base}/expense-heads`, { name: name.trim(), active: true })
    setName(''); load.reload()
  }, 'Expense head added')
  const toggle = (h: ExpenseHead) => act(async () => { await api.post(`${o.base}/expense-heads`, { id: h.id, name: h.name, active: !h.active }); load.reload() },
    h.active ? 'Switched off' : 'Switched on')

  return (
    <div class="stack">
      {canEdit && (
        <div class="card row">
          <div class="grow"><Input value={name} onValue={setName} placeholder="New head, e.g. Vegetables" maxLength={40} onEnter={() => void add()} /></div>
          <button class="btn" disabled={a.busy} onClick={() => void add()}>Add</button>
        </div>
      )}
      <ErrorBox error={a.error} />
      <Loaded load={load}>{(heads) => !heads.length ? <div class="card"><Empty>No expense heads yet.</Empty></div> : (
        <div class="card flush">
          <table class="table">
            <tbody>{heads.map((h) => (
              <tr key={h.id} class={h.active ? '' : 'off'}>
                <td>{h.name}{!h.active && <> <span class="badge grey">Off</span></>}</td>
                <td class="right">{canEdit && <div class="row" style={{ justifyContent: 'flex-end', gap: 6 }}>
                  <button class="btn small ghost" onClick={() => setRename(h)}>Rename</button>
                  <button class="btn small ghost" onClick={() => void toggle(h)}>{h.active ? 'Switch off' : 'Switch on'}</button>
                </div>}</td>
              </tr>
            ))}</tbody>
          </table>
        </div>
      )}</Loaded>
      {rename && <RenameHead h={rename} onClose={() => setRename(null)} onSaved={() => { setRename(null); load.reload() }} />}
    </div>
  )
}

function RenameHead({ h, onClose, onSaved }: { h: ExpenseHead; onClose: () => void; onSaved: () => void }) {
  const o = useOutlet()
  const [name, setName] = useState(h.name)
  const a = useAction()
  const save = () => a.run(async () => {
    if (!name.trim()) throw new Invalid('Enter expense head name.', 'खर्च का नाम लिखें।')
    await api.post(`${o.base}/expense-heads`, { id: h.id, name: name.trim(), active: h.active })
    onSaved()
  }, 'Renamed')
  return (
    <Modal title="Rename expense head" onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button>
    </>}>
      <Field label="Name"><Input value={name} onValue={setName} maxLength={40} autoFocus onEnter={() => void save()} /></Field>
      <p class="small muted">Old vouchers show the new name too.</p>
      <ErrorBox error={a.error} />
    </Modal>
  )
}
