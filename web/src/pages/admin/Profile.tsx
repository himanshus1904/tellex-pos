// Outlet identity printed on bills: name, address, GSTIN, FSSAI, bill numbers, GST mode, UPI.

import { useState } from 'preact/hooks'
import { api } from '../../api'
import { cleanPhone, GST_RATES, pct } from '../../format'
import { useSession } from '../../session'
import type { OutletProfile } from '../../types'
import { Check, ErrorBox, Field, Input, Invalid, Loaded, PageHead, Select, useAction, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'

const STATES = ['Andaman and Nicobar Islands', 'Andhra Pradesh', 'Arunachal Pradesh', 'Assam', 'Bihar', 'Chandigarh', 'Chhattisgarh',
  'Dadra and Nagar Haveli and Daman and Diu', 'Delhi', 'Goa', 'Gujarat', 'Haryana', 'Himachal Pradesh', 'Jammu and Kashmir', 'Jharkhand',
  'Karnataka', 'Kerala', 'Ladakh', 'Lakshadweep', 'Madhya Pradesh', 'Maharashtra', 'Manipur', 'Meghalaya', 'Mizoram', 'Nagaland', 'Odisha',
  'Puducherry', 'Punjab', 'Rajasthan', 'Sikkim', 'Tamil Nadu', 'Telangana', 'Tripura', 'Uttar Pradesh', 'Uttarakhand', 'West Bengal']
const TAX_MODES: [string, string][] = [['GST_REGULAR', 'Regular GST (CGST + SGST on bills)'], ['GST_COMPOSITION', 'Composition scheme (no GST on bills)'], ['NO_GST', 'Not registered for GST']]

/** Same checks as the server, so mistakes show before saving. The server checks again (including the GSTIN check digit). */
export function profileProblem(p: OutletProfile): Invalid | null {
  if (p.name.trim().length < 2) return new Invalid('Enter the outlet name.', 'आउटलेट का नाम लिखें।')
  if (p.gstin.trim() && !/^\d{2}[A-Z]{5}\d{4}[A-Z][1-9A-Z]Z[0-9A-Z]$/.test(p.gstin.trim().toUpperCase()))
    return new Invalid('The GSTIN is not valid. Check it on the GST certificate.', 'GSTIN सही नहीं है। GST सर्टिफ़िकेट से देखें।')
  if (p.fssai.trim() && !/^\d{14}$/.test(p.fssai.trim())) return new Invalid('The FSSAI number has 14 digits.', 'FSSAI नंबर 14 अंकों का होता है।')
  if (p.phone.trim() && !cleanPhone(p.phone)) return new Invalid('Enter a valid 10-digit phone number.', 'सही 10 अंकों का फ़ोन नंबर लिखें।')
  if (p.upiId.trim() && !/^[A-Za-z0-9._-]{2,}@[A-Za-z]{2,}$/.test(p.upiId.trim())) return new Invalid('The UPI ID looks wrong (example: name@bank).', 'UPI ID सही नहीं लगती (जैसे: name@bank)।')
  if (!/^[A-Za-z0-9/-]{0,8}$/.test(p.billPrefix)) return new Invalid('Bill prefix: up to 8 letters, numbers, / or -.', 'बिल प्रीफ़िक्स: 8 तक अक्षर, अंक, / या -।')
  if (!(p.billStartNo >= 1 && p.billStartNo <= 9_999_999)) return new Invalid('The first bill number must be between 1 and 99,99,999.', 'पहला बिल नंबर 1 से 99,99,999 के बीच हो।')
  return null
}

export function ProfilePage() {
  const ctx = useOutlet()
  const load = useLoad(() => api.get<OutletProfile>(`${ctx.base}/profile`), [ctx.base])
  return (
    <>
      <PageHead title="Restaurant & GST" sub="Printed at the top of every bill from this outlet." />
      <Loaded load={load}>{(p) => <ProfileForm initial={p} onSaved={load.set} />}</Loaded>
    </>
  )
}

function ProfileForm({ initial, onSaved }: { initial: OutletProfile; onSaved: (p: OutletProfile) => void }) {
  const ctx = useOutlet()
  const s = useSession()
  const [p, setP] = useState(initial)
  const a = useAction()
  const set = (x: Partial<OutletProfile>) => setP({ ...p, ...x })
  const ro = !ctx.canEdit
  const gst = p.taxMode === 'GST_REGULAR'

  const save = () => a.run(async () => {
    const bad = profileProblem(p)
    if (bad) throw bad
    const body: OutletProfile = { ...p, name: p.name.trim(), gstin: p.gstin.trim().toUpperCase(), fssai: p.fssai.trim(), phone: p.phone.trim() ? cleanPhone(p.phone) ?? p.phone : '',
      upiId: p.upiId.trim(), billPrefix: p.billPrefix.trim() }
    await api.put(`${ctx.base}/profile`, body)
    onSaved(body)
    if (body.name !== ctx.outlet.name) await s.reload()
  }, 'Saved')

  return (
    <form class="stack" onSubmit={(e) => { e.preventDefault(); void save() }}>
      <div class="card stack">
        <h2>Outlet</h2>
        <div class="grid2">
          <Field label="Name on the bill"><Input value={p.name} onValue={(v) => set({ name: v })} maxLength={80} disabled={ro} /></Field>
          <Field label="Phone"><Input value={p.phone} onValue={(v) => set({ phone: v })} type="tel" inputMode="tel" disabled={ro} /></Field>
          <Field label="Email"><Input value={p.email} onValue={(v) => set({ email: v })} type="email" inputMode="email" maxLength={120} disabled={ro} /></Field>
          <Field label="State"><Select value={p.stateName} onValue={(v) => set({ stateName: v })} disabled={ro} options={[['', 'Choose state'], ...STATES.map((x) => [x, x] as [string, string])]} /></Field>
        </div>
        <Field label="Address"><textarea class="input" rows={2} maxLength={300} value={p.address} disabled={ro} onInput={(e) => set({ address: e.currentTarget.value })} /></Field>
        <div class="grid2">
          <Field label="FSSAI licence number" hint="14 digits. Required on bills for food businesses."><Input value={p.fssai} onValue={(v) => set({ fssai: v.replace(/\D/g, '').slice(0, 14) })} inputMode="numeric" disabled={ro} /></Field>
          <Field label="Time zone"><Input value={p.timezone} onValue={(v) => set({ timezone: v.trim() })} maxLength={40} disabled={ro} /></Field>
        </div>
      </div>

      <div class="card stack">
        <h2>GST</h2>
        <Field label="How this outlet charges GST"><Select value={p.taxMode} onValue={(v) => set({ taxMode: v })} options={TAX_MODES} disabled={ro} /></Field>
        {p.taxMode !== 'NO_GST' && <Field label="GSTIN" hint="15 characters, from the GST certificate of this outlet's state.">
          <Input value={p.gstin} onValue={(v) => set({ gstin: v.toUpperCase().replace(/\s/g, '').slice(0, 15) })} class="mono" disabled={ro} /></Field>}
        {gst && <>
          <div class="grid2">
            <Field label="Default GST on items" hint="Restaurants usually 5%. Items can have their own rate.">
              <Select value={String(p.defaultTaxBps)} onValue={(v) => set({ defaultTaxBps: Number(v) })} options={GST_RATES.map((r) => [String(r), pct(r)] as [string, string])} disabled={ro} />
            </Field>
          </div>
          <Check checked={p.priceInclusive} onChange={(v) => ro || set({ priceInclusive: v })}>Menu prices already include GST</Check>
          <Check checked={p.interState} onChange={(v) => ro || set({ interState: v })}>Charge IGST instead of CGST + SGST (rare for restaurants)</Check>
        </>}
        <Check checked={p.roundOff} onChange={(v) => ro || set({ roundOff: v })}>Round bill totals to the nearest rupee</Check>
      </div>

      <div class="card stack">
        <h2>Bill numbers</h2>
        <div class="grid2">
          <Field label="Prefix" hint="Optional, up to 8 characters, e.g. MG/."><Input value={p.billPrefix} onValue={(v) => set({ billPrefix: v.slice(0, 8) })} disabled={ro} /></Field>
          <Field label="First bill number" hint="Cannot change after the first bill.">
            <Input value={String(p.billStartNo)} onValue={(v) => set({ billStartNo: Number(v.replace(/\D/g, '') || '0') })} inputMode="numeric" disabled={ro} /></Field>
        </div>
        <Field label="Message at the bottom of the bill"><textarea class="input" rows={2} maxLength={200} value={p.billFooter} disabled={ro} onInput={(e) => set({ billFooter: e.currentTarget.value })} /></Field>
      </div>

      <div class="card stack">
        <h2>UPI payments</h2>
        <div class="grid2">
          <Field label="UPI ID" hint="Example: spiceroute@okaxis"><Input value={p.upiId} onValue={(v) => set({ upiId: v.trim() })} maxLength={60} disabled={ro} /></Field>
          <Field label="Name shown in the UPI app"><Input value={p.upiName} onValue={(v) => set({ upiName: v })} maxLength={60} disabled={ro} /></Field>
        </div>
        <Check checked={p.printUpiQr} onChange={(v) => ro || set({ printUpiQr: v })}>Print a UPI QR with the amount on unpaid bills</Check>
      </div>

      <ErrorBox error={a.error} />
      {!ro && <div><button class="btn big" disabled={a.busy}>Save</button></div>}
    </form>
  )
}
