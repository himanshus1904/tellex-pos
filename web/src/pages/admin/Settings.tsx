// Billing settings of the outlet: charges, discount limits, printing, locking, wallet, offline billing.

import { useState } from 'preact/hooks'
import { api } from '../../api'
import { parsePct, rupees } from '../../format'
import type { OutletSettings } from '../../types'
import { Check, ErrorBox, Field, Input, Invalid, Loaded, MoneyInput, PageHead, Segmented, Select, useAction, useLoad } from '../../ui/kit'
import { ColoursPanel } from './Colours'
import { useOutlet } from '../Console'

/** Percent field bound to basis points; null while the text is not a valid percent. */
function PctInput({ bps, onBps, disabled }: { bps: number | null; onBps: (b: number | null) => void; disabled?: boolean }) {
  const [text, setText] = useState(bps === null ? '' : String(bps / 100))
  const bad = text.trim() !== '' && parsePct(text) === null
  return <input class={'input num' + (bad ? ' bad' : '')} inputMode="decimal" value={text} disabled={disabled} placeholder="0"
    onInput={(e) => { const t = e.currentTarget.value; setText(t); onBps(t.trim() === '' ? 0 : parsePct(t)) }} />
}
function IntInput({ n, onN, disabled }: { n: number; onN: (n: number) => void; disabled?: boolean }) {
  return <Input value={String(n)} onValue={(v) => onN(Number(v.replace(/\D/g, '').slice(0, 4) || '0'))} inputMode="numeric" disabled={disabled} />
}

const CHARGE_TYPES: [string, string][] = [['NONE', 'No charge'], ['FIXED', 'Fixed amount'], ['PERCENT', 'Percent of items']]

/** Its own entry in the side menu, so the colour is easy to find. */
export function ColoursPage() {
  return (
    <>
      <PageHead title="Colours" sub="Pick the colour of your restaurant. It changes on every screen and device, live." />
      <ColoursPanel />
    </>
  )
}

export function SettingsPage() {
  const ctx = useOutlet()
  const load = useLoad(() => api.get<OutletSettings>(`${ctx.base}/settings`), [ctx.base])
  // the colour belongs to the whole restaurant, so only its owner sees (and changes) it
  const [tab, setTab] = useState<'billing' | 'colours'>('billing')
  const owner = ctx.role === 'OWNER'
  return (
    <>
      <PageHead title="Settings" sub={tab === 'colours' ? 'The colour of your restaurant on every screen.' : 'How the counter and waiter phones of this outlet work.'}>
        {owner && <Segmented label="Settings" value={tab} onChange={setTab} options={[['billing', 'Billing'], ['colours', 'Colours']]} />}
      </PageHead>
      {tab === 'colours' && owner ? <ColoursPanel /> : <Loaded load={load}>{(s) => <SettingsForm initial={s} onSaved={load.set} />}</Loaded>}
    </>
  )
}

/** Values being edited: percent / money fields can be null while the typed text is not valid. */
type Form = Omit<OutletSettings, 'parcelChargeValue' | 'deliveryChargeValue' | 'cashierMaxDiscountBps' | 'walletBonusBps' | 'avgBillTarget' | 'discountCapBps'> & {
  parcelChargeValue: number | null; deliveryChargeValue: number | null; cashierMaxDiscountBps: number | null; walletBonusBps: number | null
  avgBillTarget: number | null; discountCapBps: number | null
}

function SettingsForm({ initial, onSaved }: { initial: OutletSettings; onSaved: (s: OutletSettings) => void }) {
  const ctx = useOutlet()
  const [f, setF] = useState<Form>(initial)
  const a = useAction()
  const set = (x: Partial<Form>) => setF({ ...f, ...x })
  const ro = !ctx.canEdit

  const save = () => a.run(async () => {
    const need = (v: number | null, what: string, max: number, money = false): number => {
      if (v === null || v < 0 || v > max) throw new Invalid(`${what} must be ${money ? '₹0 to ₹' + rupees(max) : '0% to ' + max / 100 + '%'}.`)
      return v
    }
    const charge = (t: string, v: number | null, what: string) => t === 'PERCENT' ? need(v, what, 5000) : t === 'FIXED' ? need(v, what, 1_000_000, true) : 0
    if (f.idleLockMinutes < 1 || f.idleLockMinutes > 240) throw new Invalid('Auto-lock must be 1 to 240 minutes.', 'ऑटो-लॉक 1 से 240 मिनट के बीच होना चाहिए।')
    if (f.billCopies > 5 || f.kotCopies > 5) throw new Invalid('Copies must be 0 to 5.', 'कॉपी 0 से 5 के बीच होनी चाहिए।')
    if (f.offlineLimitHours < 1 || f.offlineLimitHours > 168) throw new Invalid('Offline billing limit must be 1 to 168 hours.', 'ऑफ़लाइन बिलिंग की सीमा 1 से 168 घंटे के बीच होनी चाहिए।')
    if (f.reportEmail.trim() && !/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(f.reportEmail.trim())) throw new Invalid('The report email looks wrong.', 'रिपोर्ट का ईमेल सही नहीं लग रहा।')
    const body: OutletSettings = {
      ...f,
      parcelChargeValue: charge(f.parcelChargeType, f.parcelChargeValue, 'Parcel charge'),
      deliveryChargeValue: charge(f.deliveryChargeType, f.deliveryChargeValue, 'Delivery charge'),
      cashierMaxDiscountBps: need(f.cashierMaxDiscountBps, 'Cashier discount limit', 10_000),
      walletBonusBps: need(f.walletBonusBps, 'Wallet bonus', 5000),
      avgBillTarget: need(f.avgBillTarget, 'Average bill target', 100_000_000, true),
      discountCapBps: need(f.discountCapBps, 'Discount alert level', 10_000),
      reportEmail: f.reportEmail.trim(),
    }
    await api.put(`${ctx.base}/settings`, body)
    onSaved(body)
  }, 'Saved')

  const charge = (label: string, type: string, value: number | null, setType: (t: string) => void, setValue: (v: number | null) => void) => (
    <div class="grid2">
      <Field label={label}><Select value={type} onValue={(t) => { setType(t) }} options={CHARGE_TYPES} disabled={ro} /></Field>
      {type === 'FIXED' && <Field label="Amount (₹)"><MoneyInput paise={value} onPaise={setValue} /></Field>}
      {type === 'PERCENT' && <Field label="Percent of items"><PctInput key={type} bps={value} onBps={setValue} disabled={ro} /></Field>}
    </div>
  )

  return (
    <form class="stack" onSubmit={(e) => { e.preventDefault(); void save() }}>
      <div class="card stack">
        <h2>Charges</h2>
        {charge('Parcel / packing charge (takeaway)', f.parcelChargeType, f.parcelChargeValue, (t) => set({ parcelChargeType: t, parcelChargeValue: 0 }), (v) => set({ parcelChargeValue: v }))}
        {charge('Delivery charge', f.deliveryChargeType, f.deliveryChargeValue, (t) => set({ deliveryChargeType: t, deliveryChargeValue: 0 }), (v) => set({ deliveryChargeValue: v }))}
      </div>

      <div class="card stack">
        <h2>Discounts and bills</h2>
        <div class="grid2">
          <Field label="Cashier may give discount up to (%)" hint="Above this, a manager approves with their PIN."><PctInput bps={f.cashierMaxDiscountBps} onBps={(b) => set({ cashierMaxDiscountBps: b })} disabled={ro} /></Field>
          <Field label="Warn when discounts pass (% of sales)" hint="Shown on the dashboard."><PctInput bps={f.discountCapBps} onBps={(b) => set({ discountCapBps: b })} disabled={ro} /></Field>
          <Field label="Average bill target (₹)" hint="0 = not shown."><MoneyInput paise={f.avgBillTarget} onPaise={(p) => set({ avgBillTarget: p })} /></Field>
        </div>
        <Check checked={f.ownerOnlyVoid} onChange={(v) => ro || set({ ownerOnlyVoid: v })}>Only the owner can remove (void) a bill</Check>
        <Check checked={f.blockOutOfStock} onChange={(v) => ro || set({ blockOutOfStock: v })}>Stop selling items when their stock runs out</Check>
      </div>

      <div class="card stack">
        <h2>Printing</h2>
        <div class="grid2">
          <div class="stack">
            <Check checked={f.autoPrintKot} onChange={(v) => ro || set({ autoPrintKot: v })}>Print KOT when an order is sent</Check>
            <Field label="KOT copies"><IntInput n={f.kotCopies} onN={(n) => set({ kotCopies: n })} disabled={ro} /></Field>
          </div>
          <div class="stack">
            <Check checked={f.autoPrintBill} onChange={(v) => ro || set({ autoPrintBill: v })}>Print the bill when it is made</Check>
            <Field label="Bill copies"><IntInput n={f.billCopies} onN={(n) => set({ billCopies: n })} disabled={ro} /></Field>
          </div>
        </div>
      </div>

      <div class="card stack">
        <h2>Devices</h2>
        <div class="grid2">
          <Field label="Lock after (minutes without use)" hint="Staff sign in again with their PIN."><IntInput n={f.idleLockMinutes} onN={(n) => set({ idleLockMinutes: n })} disabled={ro} /></Field>
          <Field label="Counter may bill offline for up to (hours)" hint="Bills made without internet upload when it is back."><IntInput n={f.offlineLimitHours} onN={(n) => set({ offlineLimitHours: n })} disabled={ro} /></Field>
        </div>
      </div>

      <div class="card stack">
        <h2>Customers and reports</h2>
        <div class="grid2">
          <Field label="Wallet top-up bonus (%)" hint="Extra balance given on each top-up. 0 = none."><PctInput bps={f.walletBonusBps} onBps={(b) => set({ walletBonusBps: b })} disabled={ro} /></Field>
          <Field label="Email for the day-end report"><Input value={f.reportEmail} onValue={(v) => set({ reportEmail: v })} type="email" inputMode="email" maxLength={120} disabled={ro} /></Field>
        </div>
      </div>

      <ErrorBox error={a.error} />
      {!ro && <div><button class="btn big" disabled={a.busy}>Save</button></div>}
    </form>
  )
}
