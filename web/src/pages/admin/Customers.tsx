// Customers of the business (shared across outlets); credit, dues and wallet are per outlet.

import { useState } from 'preact/hooks'
import { api, qs, requestId } from '../../api'
import { cleanPhone, date, money } from '../../format'
import { useLive } from '../../live'
import type { Customer, CustomerIn, LedgerRow, ReceiptRes, TopUpRes } from '../../types'
import { Check, Drawer, Empty, ErrorBox, Field, Input, Invalid, Loaded, Modal, MoneyInput, PageHead, Select, Tabs, toast, useAction, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'

const MODES: [string, string][] = [['CASH', 'Cash'], ['UPI', 'UPI'], ['CARD', 'Card']]
const GSTIN = /^[0-9]{2}[A-Z0-9]{10}[0-9A-Z]{3}$/

export function CustomersPage() {
  const o = useOutlet()
  const canEdit = ['OWNER', 'MANAGER', 'ACCOUNTANT'].includes(o.role)
  const [tab, setTab] = useState<'all' | 'dues'>('all')
  const [q, setQ] = useState('')
  const [search, setSearch] = useState('')
  const [edit, setEdit] = useState<Customer | 'new' | null>(null)
  const [open, setOpen] = useState<string | null>(null)
  const [importing, setImporting] = useState(false)

  const load = useLoad(() => tab === 'dues'
    ? api.get<Customer[]>(`${o.base}/customers/dues`)
    : api.get<Customer[]>(`${o.base}/customers${qs({ q: search })}`), [o.base, tab, search])
  useLive(o.live, ['customers', 'bills'], load.reload)

  return (
    <div class="stack">
      <PageHead title="Customers & dues" sub="Customers are shared by all outlets of the business. Credit, dues and wallet are kept per outlet.">
        {canEdit && <>
          <button class="btn ghost" onClick={() => setImporting(true)}>Import CSV</button>
          <button class="btn" onClick={() => setEdit('new')}>Add customer</button>
        </>}
      </PageHead>
      <Tabs tabs={[['all', 'All customers'], ['dues', 'With dues']]} on={tab} set={setTab} />
      {tab === 'all' && (
        <div class="row">
          <div class="grow"><Input value={q} onValue={setQ} placeholder="Search name or mobile" onEnter={() => setSearch(q.trim())} maxLength={40} /></div>
          <button class="btn ghost" onClick={() => setSearch(q.trim())}>Search</button>
        </div>
      )}
      <Loaded load={load}>{(list) => {
        if (!list.length) return <div class="card"><Empty>{tab === 'dues' ? 'No customer has dues at this outlet.' : search ? 'No customer matches.' : 'No customers yet.'}</Empty></div>
        const dues = list.reduce((s, c) => s + Math.max(0, c.outstanding), 0)
        return (
          <div class="card flush scroll">
            <table class="table">
              <thead><tr><th>Name</th><th>Mobile</th><th>Credit</th><th class="right">Dues</th><th class="right">Wallet</th><th>Messages</th></tr></thead>
              <tbody>
                {list.map((c) => (
                  <tr key={c.id} class={'click' + (c.active ? '' : ' off')} onClick={() => setOpen(c.id)}>
                    <td><b>{c.name}</b>{!c.active && <> <span class="badge grey">Off</span></>}{c.gstin && <div class="small muted">GSTIN {c.gstin}</div>}</td>
                    <td class="tab">{c.phone}</td>
                    <td>{c.isCredit ? <span class="badge">Allowed{c.creditLimit > 0 && ` · limit ${money(c.creditLimit)}`}</span> : <span class="muted">—</span>}</td>
                    <td class="right num">{c.outstanding > 0 ? <b style={{ color: 'var(--danger)' }}>{money(c.outstanding)}</b> : '—'}</td>
                    <td class="right num">{c.wallet > 0 ? money(c.wallet) : '—'}</td>
                    <td>{c.optOut ? <span class="badge grey">Opted out</span> : c.consent ? <span class="badge ok">Yes</span> : <span class="muted">—</span>}</td>
                  </tr>
                ))}
                {tab === 'dues' && <tr><td colSpan={3}><b>Total dues</b></td><td class="right num"><b>{money(dues)}</b></td><td colSpan={2} /></tr>}
              </tbody>
            </table>
            {list.length >= 200 && <p class="small muted" style={{ padding: '8px 12px' }}>Showing the first 200. Search to find others.</p>}
          </div>
        )
      }}</Loaded>
      {edit && <CustomerForm base={o.base} c={edit === 'new' ? null : edit} onClose={() => setEdit(null)} onSaved={(id) => { setEdit(null); load.reload(); if (edit === 'new') setOpen(id) }} />}
      {open && <CustomerDetail base={o.base} id={open} canEdit={canEdit} onClose={() => setOpen(null)} onEdit={(c) => { setOpen(null); setEdit(c) }} onChanged={load.reload} />}
      {importing && <ImportCsv base={o.base} onClose={() => setImporting(false)} onDone={() => { setImporting(false); load.reload() }} />}
    </div>
  )
}

function CustomerForm({ base, c, onClose, onSaved }: { base: string; c: Customer | null; onClose: () => void; onSaved: (id: string) => void }) {
  const [name, setName] = useState(c?.name ?? '')
  const [phone, setPhone] = useState(c?.phone ?? '')
  const [address, setAddress] = useState(c?.address ?? '')
  const [gstin, setGstin] = useState(c?.gstin ?? '')
  const [isCredit, setIsCredit] = useState(c?.isCredit ?? false)
  const [limit, setLimit] = useState<number | null>(c?.creditLimit ?? 0)
  const [consent, setConsent] = useState(c?.consent ?? false)
  const [optOut, setOptOut] = useState(c?.optOut ?? false)
  const [active, setActive] = useState(c?.active ?? true)
  const a = useAction()

  const save = () => a.run(async () => {
    const p = cleanPhone(phone)
    if (!name.trim()) throw new Invalid('Enter customer name.', 'ग्राहक का नाम लिखें।')
    if (!p) throw new Invalid('Enter a valid 10-digit mobile number.', 'सही 10 अंकों का मोबाइल नंबर लिखें।')
    const g = gstin.trim().toUpperCase()
    if (g && !GSTIN.test(g)) throw new Invalid('GSTIN should be 15 letters and digits, like 29ABCDE1234F1Z5.', 'GSTIN 15 अक्षर और अंक का होना चाहिए, जैसे 29ABCDE1234F1Z5।')
    if (isCredit && limit === null) throw new Invalid('Enter the credit limit (0 for no limit).', 'उधार की सीमा लिखें (सीमा न हो तो 0)।')
    const body: CustomerIn = {
      id: c?.id ?? null, name: name.trim(), phone: p, address: address.trim(), gstin: g, isCredit, creditLimit: isCredit ? limit ?? 0 : 0,
      consent: consent && !optOut, optOut, active,
    }
    const r = await api.post<{ id: string }>(`${base}/customers`, body)
    toast(c ? 'Customer saved' : 'Customer added')
    onSaved(r.id)
  })

  return (
    <Modal title={c ? 'Edit customer' : 'Add customer'} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button>
    </>}>
      <div class="grid2">
        <Field label="Name"><Input value={name} onValue={setName} maxLength={60} autoFocus /></Field>
        <Field label="Mobile"><Input value={phone} onValue={setPhone} type="tel" inputMode="tel" maxLength={16} /></Field>
      </div>
      <Field label="Address"><Input value={address} onValue={setAddress} maxLength={200} /></Field>
      <Field label="GSTIN (for business customers)" hint="Printed on the bill as a B2B invoice."><Input value={gstin} onValue={(v) => setGstin(v.toUpperCase())} maxLength={15} /></Field>
      <Check checked={isCredit} onChange={setIsCredit}>Allow credit (pay later) at this outlet</Check>
      {isCredit && <Field label="Credit limit (₹)" hint="0 means no limit."><MoneyInput paise={limit} onPaise={setLimit} /></Field>}
      <Check checked={consent && !optOut} onChange={(v) => { setConsent(v); if (v) setOptOut(false) }}>Customer agreed to get bill and offer messages</Check>
      <Check checked={optOut} onChange={(v) => { setOptOut(v); if (v) setConsent(false) }}>Customer asked for no messages</Check>
      {c && <Check checked={active} onChange={setActive}>Active</Check>}
      <ErrorBox error={a.error} />
    </Modal>
  )
}

type Period = '30' | '90' | '365'

function CustomerDetail({ base, id, canEdit, onClose, onEdit, onChanged }: {
  base: string; id: string; canEdit: boolean; onClose: () => void; onEdit: (c: Customer) => void; onChanged: () => void
}) {
  const [period, setPeriod] = useState<Period>('90')
  const [action, setAction] = useState<'receive' | 'topup' | null>(null)
  const cust = useLoad(() => api.get<Customer>(`${base}/customers/${id}`), [base, id])
  const ledger = useLoad(() => {
    const to = Date.now() + 60_000
    return api.get<{ opening: number; rows: LedgerRow[] }>(`${base}/customers/${id}/ledger${qs({ from: to - Number(period) * 86_400_000, to })}`)
  }, [base, id, period])
  const changed = () => { cust.reload(); ledger.reload(); onChanged() }

  return (
    <Drawer title="Customer" onClose={onClose} wide>
      <Loaded load={cust}>{(c) => (
        <div class="stack">
          <div class="row top">
            <div class="grow">
              <h2 style={{ margin: 0 }}>{c.name}</h2>
              <div class="small muted">{c.phone}{c.address && ` · ${c.address}`}{c.gstin && ` · GSTIN ${c.gstin}`}</div>
            </div>
            {canEdit && <button class="btn ghost small" onClick={() => onEdit(c)}>Edit</button>}
          </div>
          <div class="tiles">
            <div class="tile"><div class="k">Dues</div><div class="v" style={c.outstanding > 0 ? { color: 'var(--danger)' } : undefined}>{money(c.outstanding)}</div></div>
            <div class="tile"><div class="k">Wallet balance</div><div class="v">{money(c.wallet)}</div></div>
            <div class="tile"><div class="k">Credit</div><div class="v" style={{ fontSize: 16 }}>{c.isCredit ? (c.creditLimit > 0 ? `Limit ${money(c.creditLimit)}` : 'No limit') : 'Not allowed'}</div></div>
          </div>
          {canEdit && !action && (
            <div class="row">
              <button class="btn" disabled={c.outstanding <= 0} onClick={() => setAction('receive')}>Receive dues</button>
              <button class="btn ghost" onClick={() => setAction('topup')}>Add money to wallet</button>
            </div>
          )}
          {action === 'receive' && <MoneyForm kind="receive" base={base} c={c} onClose={() => setAction(null)} onDone={changed} />}
          {action === 'topup' && <MoneyForm kind="topup" base={base} c={c} onClose={() => setAction(null)} onDone={changed} />}
          <div class="row"><h3 class="grow" style={{ margin: 0 }}>Account at this outlet</h3>
            <div class="pill-row">{(['30', '90', '365'] as Period[]).map((p) => <button key={p} class={'pill' + (period === p ? ' on' : '')} onClick={() => setPeriod(p)}>{p} days</button>)}</div>
          </div>
          <Loaded load={ledger}>{(l) => (
            <div class="scroll" style={{ maxHeight: 340 }}>
              <table class="table small">
                <thead><tr><th>Date</th><th>Details</th><th class="right">Debit</th><th class="right">Credit</th><th class="right">Balance</th></tr></thead>
                <tbody>
                  <tr><td /><td class="muted">Opening balance</td><td /><td /><td class="right num">{money(l.opening)}</td></tr>
                  {l.rows.map((r, i) => (
                    <tr key={i}><td class="tab">{date(r.at)}</td><td>{r.narration}</td>
                      <td class="right num">{r.debit ? money(r.debit) : ''}</td><td class="right num">{r.credit ? money(r.credit) : ''}</td>
                      <td class="right num">{money(r.balance)}</td></tr>
                  ))}
                  {!l.rows.length && <tr><td colSpan={5} class="muted">No entries in this period.</td></tr>}
                </tbody>
              </table>
              <p class="small muted">Debit = the customer owes more (credit bills); credit = the customer paid.</p>
            </div>
          )}</Loaded>
        </div>
      )}</Loaded>
    </Drawer>
  )
}

/** Receive dues or top up the wallet. One request id per open form: a retry after a dropped connection never takes money twice. */
function MoneyForm({ kind, base, c, onClose, onDone }: { kind: 'receive' | 'topup'; base: string; c: Customer; onClose: () => void; onDone: () => void }) {
  const [amount, setAmount] = useState<number | null>(kind === 'receive' ? c.outstanding : null)
  const [mode, setMode] = useState('CASH')
  const [reference, setReference] = useState('')
  const [note, setNote] = useState('')
  const [rid] = useState(requestId)
  const [done, setDone] = useState<string | null>(null)
  const a = useAction()

  const save = () => a.run(async () => {
    if (!amount || amount <= 0) throw new Invalid('Enter the amount.', 'राशि लिखें।')
    if (kind === 'receive' && amount > c.outstanding) throw new Invalid(`Amount is more than the due ${money(c.outstanding)}.`, `राशि बकाया ${money(c.outstanding)} से ज़्यादा है।`)
    const body = { amount, mode, reference: reference.trim(), note: note.trim(), requestId: rid }
    if (kind === 'receive') {
      const r = await api.post<ReceiptRes>(`${base}/customers/${c.id}/receive`, body)
      setDone(`Receipt no. ${r.no}: ${money(r.amount)} received. Dues now ${money(r.dueAfter)}.`)
      toast('Payment received')
    } else {
      const r = await api.post<TopUpRes>(`${base}/customers/${c.id}/topup`, body)
      setDone(`${money(r.paid)} added${r.bonus > 0 ? ` + ${money(r.bonus)} bonus` : ''}. Wallet balance ${money(r.balance)}.`)
      toast('Wallet topped up')
    }
    onDone()
  })

  if (done) return <div class="okmsg row"><span class="grow">{done}</span><button class="btn small ghost" onClick={onClose}>OK</button></div>
  return (
    <div class="card stack" style={{ background: 'var(--paper)' }}>
      <h3>{kind === 'receive' ? `Receive dues (due ${money(c.outstanding)})` : 'Add money to wallet'}</h3>
      <div class="grid3">
        <Field label="Amount (₹)"><MoneyInput paise={amount} onPaise={setAmount} autoFocus /></Field>
        <Field label="Paid by"><Select value={mode} onValue={setMode} options={MODES} label="Paid by" /></Field>
        {mode !== 'CASH' && <Field label="UTR / reference"><Input value={reference} onValue={setReference} maxLength={60} /></Field>}
        {kind === 'receive' && <Field label="Note"><Input value={note} onValue={setNote} maxLength={200} /></Field>}
      </div>
      {kind === 'topup' && <p class="small muted">Any wallet bonus set in Billing settings is added automatically.</p>}
      <ErrorBox error={a.error} />
      <div class="row">
        <button class="btn" disabled={a.busy} onClick={() => void save()}>{kind === 'receive' ? 'Receive ' : 'Add '}{amount ? money(amount) : ''}</button>
        <button class="btn ghost" disabled={a.busy} onClick={onClose}>Cancel</button>
      </div>
    </div>
  )
}

function ImportCsv({ base, onClose, onDone }: { base: string; onClose: () => void; onDone: () => void }) {
  const [csv, setCsv] = useState('')
  const [file, setFile] = useState('')
  const [errors, setErrors] = useState<string[]>([])
  const a = useAction()

  const pick = (f: File | undefined) => {
    setErrors([])
    if (!f) return
    if (f.size > 2_000_000) { toast('The file is too big (2 MB at most).', 'bad'); return }
    setFile(f.name)
    void f.text().then(setCsv)
  }
  const run = () => a.run(async () => {
    const r = await api.post<{ added: number; errors: string[] }>(`${base}/customers/import`, { csv })
    if (r.errors.length) { setErrors(r.errors); return }
    toast(`${r.added} customers added`)
    onDone()
  })

  return (
    <Modal title="Import customers" onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy || !csv} onClick={() => void run()}>Import</button>
    </>}>
      <p>A CSV file (save from Excel as “CSV”) with these columns, in this order:</p>
      <p class="mono small">name, mobile, address, gstin, credit (Y/N), credit_limit</p>
      <p class="small muted">A first row starting with “name” is skipped. Every row is checked first; if any row has a problem nothing is added and all problems are listed. Up to 5,000 customers per file. Credit settings apply to this outlet.</p>
      <input type="file" accept=".csv,text/csv" onChange={(e) => pick(e.currentTarget.files?.[0])} />
      {file && <p class="small">{file}: {csv.split(/\r?\n/).filter((l) => l.trim()).length} lines</p>}
      <ErrorBox error={a.error} />
      {errors.length > 0 && <div class="err" style={{ maxHeight: 220, overflow: 'auto' }}>{errors.slice(0, 100).map((e, i) => <div key={i}>{e}</div>)}{errors.length > 100 && <div>…and {errors.length - 100} more</div>}</div>}
    </Modal>
  )
}
