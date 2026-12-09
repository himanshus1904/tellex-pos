// Who may sign in to this website for the business (owner, managers, accountants), and the business's outlets.

import { useState } from 'preact/hooks'
import { api } from '../../api'
import { cleanPhone } from '../../format'
import { useSession } from '../../session'
import type { BizMember } from '../../types'
import { act, Check, confirmDialog, Empty, ErrorBox, Field, Input, Invalid, Loaded, Modal, PageHead, Select, useAction, useLoad } from '../../ui/kit'
import { roleLabel, useOutlet } from '../Console'

const ROLE_HELP: [string, string][] = [
  ['OWNER', 'Everything, including who can use the website. Only the owner can remove bills when the outlet is set that way.'],
  ['MANAGER', 'Everything else: menu, tables, staff, devices, settings, bills and reports.'],
  ['ACCOUNTANT', 'Bills, reports, customers and dues, expenses and stock.'],
]

export function TeamPage() {
  const ctx = useOutlet()
  const s = useSession()
  const path = `/v1/businesses/${ctx.business.id}/members`
  const load = useLoad(() => api.get<BizMember[]>(path), [path])
  const [edit, setEdit] = useState<BizMember | null>(null)
  const [newOutlet, setNewOutlet] = useState(false)
  const owner = ctx.business.role === 'OWNER'
  const outletName = (id: string) => ctx.business.outlets.find((o) => o.id === id)?.name ?? '—'

  const remove = async (m: BizMember) => {
    if (!await confirmDialog(`Remove ${m.name || m.phone}?`, <p>They can no longer sign in to this restaurant's website.</p>, 'Remove')) return
    await act(() => api.del(`${path}/${encodeURIComponent(m.phone)}`), 'Removed')
    load.reload()
  }

  return (
    <>
      <PageHead title="Website access" sub="People who sign in here with their mobile number. Counter staff use a PIN instead (Staff & PINs).">
        {owner && <button class="btn" onClick={() => setEdit({ phone: '', name: '', role: 'MANAGER', allOutlets: true, outlets: [] })}>Add person</button>}
      </PageHead>
      <div class="card" style={{ marginBottom: 14 }}>
        {ROLE_HELP.map(([r, t]) => <p key={r} class="small"><b>{roleLabel(r)}:</b> {t}</p>)}
      </div>
      <Loaded load={load}>{(list) => (
        <div class="card flush" style={{ marginBottom: 14 }}>
          {list.length === 0 ? <Empty>No one yet.</Empty> : (
            <div class="scroll"><table class="table">
              <thead><tr><th>Name</th><th>Mobile</th><th>Role</th><th>Outlets</th><th /></tr></thead>
              <tbody>{list.map((m) => (
                <tr key={m.phone}>
                  <td><b>{m.name || '—'}</b></td>
                  <td class="mono small">{m.phone}</td>
                  <td>{roleLabel(m.role)}</td>
                  <td class="small">{m.allOutlets ? 'All outlets' : m.outlets.map(outletName).join(', ')}</td>
                  <td class="right">{owner && m.role !== 'OWNER' && <div class="row" style={{ justifyContent: 'flex-end' }}>
                    <button class="btn ghost small" onClick={() => setEdit(m)}>Edit</button>
                    <button class="btn danger ghost small" onClick={() => void remove(m)}>Remove</button>
                  </div>}</td>
                </tr>
              ))}</tbody>
            </table></div>
          )}
        </div>
      )}</Loaded>

      <div class="card">
        <div class="row"><h2 class="grow">Outlets of {ctx.business.name}</h2>{owner && <button class="btn ghost" onClick={() => setNewOutlet(true)}>Add outlet</button>}</div>
        <div class="stack">{ctx.business.outlets.map((o) => (
          <div key={o.id} class="row"><b>{o.name}</b>{!o.usable && <span class="badge run">{o.reason || o.status}</span>}{!o.setupDone && <span class="badge grey">Setup not finished</span>}</div>
        ))}</div>
        <p class="small muted" style={{ marginTop: 10 }}>All outlets share the menu and the staff list. Each outlet has its own tables, printers, devices, GST details and bill numbers.</p>
      </div>

      {edit && <MemberForm m={edit} path={path} onClose={() => setEdit(null)} onSaved={() => { setEdit(null); load.reload() }} />}
      {newOutlet && <NewOutlet onClose={() => setNewOutlet(false)} onSaved={async () => { setNewOutlet(false); await s.reload() }} />}
    </>
  )
}

function MemberForm({ m, path, onClose, onSaved }: { m: BizMember; path: string; onClose: () => void; onSaved: () => void }) {
  const ctx = useOutlet()
  const isNew = !m.phone
  const [e, setE] = useState(m)
  const a = useAction()
  const set = (p: Partial<BizMember>) => setE({ ...e, ...p })
  const save = () => a.run(async () => {
    const phone = cleanPhone(e.phone)
    if (!phone) throw new Invalid('Enter a valid 10-digit mobile number.', 'सही 10 अंकों का मोबाइल नंबर लिखें।')
    if (!e.allOutlets && e.outlets.length === 0) throw new Invalid('Choose at least one outlet.', 'कम से कम एक आउटलेट चुनें।')
    await api.post(path, { phone, name: e.name.trim(), role: e.role, allOutlets: e.allOutlets, outlets: e.allOutlets ? [] : e.outlets })
    onSaved()
  }, 'Saved')
  return (
    <Modal title={isNew ? 'Add person' : `Edit ${m.name || m.phone}`} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button>
    </>}>
      <div class="grid2">
        <Field label="Mobile number" hint="They sign in with a code sent to this number.">
          <Input value={e.phone} onValue={(v) => set({ phone: v })} type="tel" inputMode="tel" disabled={!isNew} autoFocus={isNew} />
        </Field>
        <Field label="Name"><Input value={e.name} onValue={(v) => set({ name: v })} maxLength={60} /></Field>
        <Field label="Role"><Select value={e.role} onValue={(v) => set({ role: v })} options={[['MANAGER', 'Manager'], ['ACCOUNTANT', 'Accountant']]} /></Field>
      </div>
      {ctx.business.outlets.length > 1 && (
        <div class="stack">
          <Check checked={e.allOutlets} onChange={(v) => set({ allOutlets: v })}>All outlets (including ones added later)</Check>
          {!e.allOutlets && <div class="row">{ctx.business.outlets.map((o) => (
            <Check key={o.id} checked={e.outlets.includes(o.id)} onChange={(v) => set({ outlets: v ? [...e.outlets, o.id] : e.outlets.filter((x) => x !== o.id) })}>{o.name}</Check>
          ))}</div>}
        </div>
      )}
      <ErrorBox error={a.error} />
    </Modal>
  )
}

function NewOutlet({ onClose, onSaved }: { onClose: () => void; onSaved: () => Promise<void> }) {
  const ctx = useOutlet()
  const [name, setName] = useState('')
  const a = useAction()
  const save = () => a.run(async () => {
    await api.post(`/v1/businesses/${ctx.business.id}/outlets`, { name: name.trim() })
    await onSaved()
  }, 'Outlet added')
  return (
    <Modal title="Add outlet" onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy || name.trim().length < 2} onClick={() => void save()}>Add</button>
    </>}>
      <Field label="Outlet name" hint="For example the area: Indiranagar."><Input value={name} onValue={setName} maxLength={60} autoFocus onEnter={() => void save()} /></Field>
      <p class="small muted">The new outlet gets the shared menu. Set up its tables, printers, devices and GST details after adding it.</p>
      <ErrorBox error={a.error} />
    </Modal>
  )
}
