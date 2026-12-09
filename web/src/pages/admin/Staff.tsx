// Staff who sign in with a PIN on the counter, waiter phones and the browser counter. Staff belong to the business
// and can be limited to some outlets.

import { useState } from 'preact/hooks'
import { api } from '../../api'
import { cleanPhone } from '../../format'
import type { Staff } from '../../types'
import { Check, Empty, ErrorBox, Field, Input, Invalid, Loaded, Modal, PageHead, Select, useAction, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'

const ROLES: [string, string][] = [['CASHIER', 'Cashier'], ['WAITER', 'Waiter'], ['ADMIN', 'Manager'], ['OWNER', 'Owner']]
const ROLE_HINT: Record<string, string> = {
  CASHIER: 'Takes orders, bills and payments, starts and ends the day.',
  WAITER: 'Takes orders and sends them to the kitchen.',
  ADMIN: 'Everything at the counter, including approvals.',
  OWNER: 'Everything, including approvals for removing bills.',
}
export const staffRole = (r: string) => ROLES.find(([k]) => k === r)?.[1] ?? r
const pinLength = (role: string) => (role === 'OWNER' ? 6 : 4)

type Edit = { id: string | null; name: string; phone: string; role: string; pin: string; active: boolean; allOutlets: boolean; outlets: string[] }

export function StaffPage() {
  const ctx = useOutlet()
  const path = `/v1/businesses/${ctx.business.id}/staff`
  const load = useLoad(() => api.get<Staff[]>(path), [path])
  const [edit, setEdit] = useState<Edit | null>(null)
  const [showOff, setShowOff] = useState(false)
  const outletName = (id: string) => ctx.business.outlets.find((o) => o.id === id)?.name ?? '—'

  return (
    <>
      <PageHead title="Staff & PINs" sub={`People who sign in with a PIN on ${ctx.business.name}'s devices.`}>
        {ctx.canEdit && <button class="btn" onClick={() => setEdit({ id: null, name: '', phone: '', role: 'CASHIER', pin: '', active: true, allOutlets: true, outlets: [] })}>Add staff</button>}
      </PageHead>
      <Loaded load={load}>{(list) => {
        const shown = list.filter((s) => showOff || s.active)
        return (
          <div class="card flush">
            <div class="card-head"><h2 class="grow">{shown.length} {shown.length === 1 ? 'person' : 'people'}</h2>
              <Check checked={showOff} onChange={setShowOff}>Show removed</Check></div>
            {shown.length === 0 ? <Empty>No staff yet. Add your cashiers and waiters so they can sign in with a PIN.</Empty> : (
              <div class="scroll"><table class="table">
                <thead><tr><th>Name</th><th>Role</th><th>Outlets</th><th>PIN</th><th /></tr></thead>
                <tbody>{shown.map((s) => (
                  <tr key={s.id} class={s.active ? '' : 'off'}>
                    <td><b>{s.name}</b>{s.phone && <div class="small muted">{s.phone}</div>}</td>
                    <td>{staffRole(s.role)}{!s.active && <> <span class="badge grey">Removed</span></>}</td>
                    <td class="small">{s.allOutlets ? 'All outlets' : s.outlets.map(outletName).join(', ')}</td>
                    <td>{s.locked ? <span class="badge bad">Locked</span> : s.hasPin ? <span class="badge ok">PIN set</span> : <span class="badge run">No PIN</span>}</td>
                    <td class="right">{ctx.canEdit && <button class="btn ghost small" onClick={() => setEdit({ id: s.id, name: s.name, phone: s.phone, role: s.role, pin: '', active: s.active, allOutlets: s.allOutlets, outlets: s.outlets })}>Edit</button>}</td>
                  </tr>
                ))}</tbody>
              </table></div>
            )}
          </div>
        )
      }}</Loaded>
      {edit && <StaffForm edit={edit} path={path} onClose={() => setEdit(null)} onSaved={() => { setEdit(null); load.reload() }} />}
    </>
  )
}

function StaffForm({ edit, path, onClose, onSaved }: { edit: Edit; path: string; onClose: () => void; onSaved: () => void }) {
  const ctx = useOutlet()
  const [e, setE] = useState(edit)
  const a = useAction()
  const set = (p: Partial<Edit>) => setE({ ...e, ...p })
  const len = pinLength(e.role)

  const save = () => a.run(async () => {
    if (!e.name.trim()) throw new Invalid('Enter a name.', 'नाम लिखें।')
    const phone = e.phone.trim() ? cleanPhone(e.phone) : ''
    if (phone === null) throw new Invalid('Enter a valid 10-digit mobile number.', 'सही 10 अंकों का मोबाइल नंबर लिखें।')
    if (!e.id && !e.pin) throw new Invalid('Set a PIN.', 'PIN सेट करें।')
    if (e.pin && !new RegExp(`^\\d{${len}}$`).test(e.pin)) throw new Invalid(`PIN must be ${len} digits.`, `PIN ${len} अंकों का हो।`)
    if (!e.allOutlets && e.outlets.length === 0) throw new Invalid('Choose at least one outlet.', 'कम से कम एक आउटलेट चुनें।')
    await api.post(path, { id: e.id, name: e.name.trim(), phone, role: e.role, pin: e.pin || null, active: e.active, allOutlets: e.allOutlets, outlets: e.allOutlets ? [] : e.outlets })
    onSaved()
  }, 'Saved')

  return (
    <Modal title={e.id ? 'Edit staff' : 'Add staff'} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button>
    </>}>
      <div class="grid2">
        <Field label="Name"><Input value={e.name} onValue={(v) => set({ name: v })} maxLength={40} autoFocus /></Field>
        <Field label="Mobile (optional)"><Input value={e.phone} onValue={(v) => set({ phone: v })} type="tel" inputMode="tel" /></Field>
        <Field label="Role" hint={ROLE_HINT[e.role]}><Select value={e.role} onValue={(v) => set({ role: v, pin: '' })} options={ROLES} /></Field>
        <Field label={e.id ? `New PIN (${len} digits)` : `PIN (${len} digits)`} hint={e.id ? 'Leave empty to keep the current PIN. A new PIN also unlocks.' : 'Not easy to guess: no 1234 or 1111.'}>
          <Input value={e.pin} onValue={(v) => set({ pin: v.replace(/\D/g, '').slice(0, len) })} type="password" inputMode="numeric" autoComplete="new-password" />
        </Field>
      </div>
      {ctx.business.outlets.length > 1 && (
        <div class="stack">
          <Check checked={e.allOutlets} onChange={(v) => set({ allOutlets: v })}>Works at all outlets</Check>
          {!e.allOutlets && <div class="row">{ctx.business.outlets.map((o) => (
            <Check key={o.id} checked={e.outlets.includes(o.id)} onChange={(v) => set({ outlets: v ? [...e.outlets, o.id] : e.outlets.filter((x) => x !== o.id) })}>{o.name}</Check>
          ))}</div>}
        </div>
      )}
      {e.id && <Check checked={e.active} onChange={(v) => set({ active: v })}>Active (untick when someone leaves; their sales stay in reports)</Check>}
      {(e.role === 'OWNER' || e.role === 'ADMIN') && ctx.role !== 'OWNER' && <div class="note">Only the owner can add or change owners and managers.</div>}
      <ErrorBox error={a.error} />
    </Modal>
  )
}
