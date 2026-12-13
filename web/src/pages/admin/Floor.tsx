// Tables & delivery: this outlet's dining areas and tables, and its delivery staff.

import { useState } from 'preact/hooks'
import { api } from '../../api'
import { cleanPhone } from '../../format'
import { useLive } from '../../live'
import type { AreaRow, FloorSetup, RiderRow, TableRow } from '../../types'
import { act, Check, confirmDialog, Empty, ErrorBox, Field, Input, Invalid, Loaded, Modal, PageHead, Select, Tabs, toast, useAction, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'

const int = (t: string, label: string, min: number, max: number) => {
  const n = Number(t.trim())
  if (!t.trim() || !Number.isInteger(n) || n < min || n > max) throw new Invalid(`${label}: enter a whole number ${min}–${max}.`, `${label}: ${min}–${max} के बीच पूरी संख्या लिखें।`)
  return n
}

export function FloorPage() {
  const [tab, setTab] = useState<'tables' | 'riders'>('tables')
  return (
    <>
      <PageHead title="Tables & delivery" sub="Dining areas and tables of this outlet, and the staff who deliver orders." />
      <Tabs tabs={[['tables', 'Areas & tables'], ['riders', 'Delivery staff']]} on={tab} set={setTab} />
      {tab === 'tables' ? <Tables /> : <Riders />}
    </>
  )
}

// ---------------------------------------------------------------- areas and tables

function Tables() {
  const ctx = useOutlet()
  const load = useLoad(() => api.get<FloorSetup>(`${ctx.base}/floor-setup`), [ctx.base])
  useLive(ctx.live, ['floor'], load.reload)
  const [area, setArea] = useState<AreaRow | 'new' | null>(null)
  const [table, setTable] = useState<{ areaId: string; t?: TableRow } | null>(null)
  const [bulk, setBulk] = useState<string | null>(null)
  const [showOff, setShowOff] = useState(false)

  const switchOff = async (t: TableRow) => {
    if (!(await confirmDialog(`Switch off table ${t.name}?`, <p class="muted">It will no longer show on the floor. A table with a running order cannot be switched off.</p>, 'Switch off'))) return
    await act(() => api.post(`${ctx.base}/tables`, { ...t, active: false }), `Table ${t.name} switched off`)
    load.reload()
  }

  return (
    <Loaded load={load}>
      {(f) => {
        const areas = f.areas.filter((a) => showOff || a.active)
        return (
          <div class="stack">
            <div class="row">
              <Check checked={showOff} onChange={setShowOff}>Show switched-off</Check>
              <span class="grow" />
              {ctx.canEdit && <button class="btn" onClick={() => setArea('new')}>Add area</button>}
            </div>
            {areas.length === 0 && <Empty>No dining areas yet. Add one (for example Main Hall, Rooftop), then add its tables.</Empty>}
            {areas.map((a) => {
              const tables = f.tables.filter((t) => t.areaId === a.id && (showOff || t.active))
              return (
                <div key={a.id} class="card flush">
                  <div class="card-head">
                    <h2 class="grow">{a.name} <span class="muted small">· {tables.filter((t) => t.active).length} tables</span></h2>
                    {!a.active && <span class="badge bad">Off</span>}
                    {ctx.canEdit && (
                      <>
                        <button class="btn ghost small" onClick={() => setArea(a)}>Edit area</button>
                        {a.active && <button class="btn ghost small" onClick={() => setBulk(a.id)}>Add many</button>}
                        {a.active && <button class="btn small" onClick={() => setTable({ areaId: a.id })}>Add table</button>}
                      </>
                    )}
                  </div>
                  {tables.length === 0 ? <Empty>No tables in this area.</Empty> : (
                    <table class="table">
                      <thead><tr><th>Table</th><th class="right">Seats</th><th>Order</th><th /></tr></thead>
                      <tbody>
                        {tables.map((t) => (
                          <tr key={t.id} class={(ctx.canEdit ? 'click ' : '') + (t.active ? '' : 'off')} onClick={() => ctx.canEdit && setTable({ areaId: a.id, t })}>
                            <td><b>{t.name}</b></td>
                            <td class="right num">{t.capacity}</td>
                            <td class="tab">{t.sortOrder}</td>
                            <td class="right" onClick={(e) => e.stopPropagation()}>
                              {!t.active ? <span class="badge bad">Off</span>
                                : ctx.canEdit && <button class="link danger" onClick={() => void switchOff(t)}>Switch off</button>}
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  )}
                </div>
              )
            })}
            {area && <AreaForm a={area === 'new' ? undefined : area} next={f.areas.length + 1} onClose={() => setArea(null)} onSaved={() => { setArea(null); load.reload() }} />}
            {table && <TableForm areas={f.areas} areaId={table.areaId} t={table.t} next={f.tables.filter((x) => x.areaId === table.areaId).length + 1}
              onClose={() => setTable(null)} onSaved={() => { setTable(null); load.reload() }} />}
            {bulk && <BulkForm area={f.areas.find((a) => a.id === bulk)!} onClose={() => setBulk(null)} onSaved={() => { setBulk(null); load.reload() }} />}
          </div>
        )
      }}
    </Loaded>
  )
}

function AreaForm({ a, next, onClose, onSaved }: { a?: AreaRow; next: number; onClose: () => void; onSaved: () => void }) {
  const ctx = useOutlet()
  const [name, setName] = useState(a?.name ?? '')
  const [sort, setSort] = useState(String(a?.sortOrder ?? next))
  const [active, setActive] = useState(a?.active ?? true)
  const x = useAction()
  const save = () => x.run(async () => {
    if (a?.active && !active && !(await confirmDialog(`Switch off ${a.name}?`, <p class="muted">All its tables are switched off too. Not possible while a table here has a running order.</p>, 'Switch off'))) return
    await api.post(`${ctx.base}/areas`, { id: a?.id ?? null, name: name.trim(), sortOrder: int(sort, 'Order', 0, 9999), active })
    toast(a ? 'Area saved' : 'Area added')
    onSaved()
  })
  return (
    <Modal title={a ? 'Edit area' : 'New area'} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button><button class="btn" disabled={x.busy} onClick={() => void save()}>Save</button>
    </>}>
      <Field label="Name" hint="For example Main Hall, AC Section, Rooftop"><Input value={name} onValue={setName} maxLength={30} autoFocus onEnter={() => void save()} /></Field>
      <Field label="Order on the floor"><Input value={sort} onValue={setSort} inputMode="numeric" /></Field>
      <Check checked={active} onChange={setActive}>In use</Check>
      <ErrorBox error={x.error} />
    </Modal>
  )
}

function TableForm({ areas, areaId, t, next, onClose, onSaved }: {
  areas: AreaRow[]; areaId: string; t?: TableRow; next: number; onClose: () => void; onSaved: () => void
}) {
  const ctx = useOutlet()
  const [area, setArea] = useState(t?.areaId ?? areaId)
  const [name, setName] = useState(t?.name ?? '')
  const [seats, setSeats] = useState(String(t?.capacity ?? 4))
  const [sort, setSort] = useState(String(t?.sortOrder ?? next))
  const [active, setActive] = useState(t?.active ?? true)
  const x = useAction()
  const save = () => x.run(async () => {
    if (t?.active && !active && !(await confirmDialog(`Switch off table ${t.name}?`, undefined, 'Switch off'))) return
    await api.post(`${ctx.base}/tables`, {
      id: t?.id ?? null, areaId: area, name: name.trim(), capacity: int(seats, 'Seats', 1, 100), sortOrder: int(sort, 'Order', 0, 9999), active,
    })
    toast(t ? 'Table saved' : 'Table added')
    onSaved()
  })
  return (
    <Modal title={t ? `Table ${t.name}` : 'New table'} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button><button class="btn" disabled={x.busy} onClick={() => void save()}>Save</button>
    </>}>
      <div class="grid2">
        <Field label="Name" hint="Short, as shown on the floor: T1, 12, R3"><Input value={name} onValue={setName} maxLength={12} autoFocus onEnter={() => void save()} /></Field>
        <Field label="Area"><Select value={area} onValue={setArea} options={areas.filter((a) => a.active || a.id === area).map((a) => [a.id, a.name] as [string, string])} /></Field>
        <Field label="Seats"><Input value={seats} onValue={setSeats} inputMode="numeric" /></Field>
        <Field label="Order on the floor"><Input value={sort} onValue={setSort} inputMode="numeric" /></Field>
      </div>
      <Check checked={active} onChange={setActive}>In use</Check>
      <ErrorBox error={x.error} />
    </Modal>
  )
}

function BulkForm({ area, onClose, onSaved }: { area: AreaRow; onClose: () => void; onSaved: () => void }) {
  const ctx = useOutlet()
  const [prefix, setPrefix] = useState('T')
  const [from, setFrom] = useState('1')
  const [count, setCount] = useState('10')
  const x = useAction()
  const preview = (() => {
    const f = Number(from), c = Number(count)
    if (!Number.isInteger(f) || !Number.isInteger(c) || c < 1) return ''
    const p = prefix.trim()
    return c === 1 ? p + f : `${p}${f}, ${p}${f + 1}${c > 2 ? ' … ' + p + (f + c - 1) : ''}`
  })()
  const save = () => x.run(async () => {
    const r = await api.post<{ count: number }>(`${ctx.base}/tables/bulk`, {
      areaId: area.id, prefix: prefix.trim(), from: int(from, 'Start number', 0, 9999), count: int(count, 'How many', 1, 100),
    })
    toast(`${r.count} tables added`)
    onSaved()
  })
  return (
    <Modal title={`Add tables to ${area.name}`} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button><button class="btn" disabled={x.busy} onClick={() => void save()}>Add tables</button>
    </>}>
      <div class="grid3">
        <Field label="Name starts with" hint="Can be empty"><Input value={prefix} onValue={setPrefix} maxLength={6} /></Field>
        <Field label="First number"><Input value={from} onValue={setFrom} inputMode="numeric" /></Field>
        <Field label="How many" hint="1–100"><Input value={count} onValue={setCount} inputMode="numeric" /></Field>
      </div>
      {preview && <p class="muted">Tables: {preview}. If any of these names already exist, nothing is added.</p>}
      <ErrorBox error={x.error} />
    </Modal>
  )
}

// ---------------------------------------------------------------- delivery staff

function Riders() {
  const ctx = useOutlet()
  const load = useLoad(() => api.get<RiderRow[]>(`${ctx.base}/riders`), [ctx.base])
  useLive(ctx.live, ['floor'], load.reload)
  const [edit, setEdit] = useState<RiderRow | 'new' | null>(null)
  return (
    <Loaded load={load}>
      {(riders) => (
        <div class="card flush">
          <div class="card-head">
            <div class="grow"><h2>Delivery staff</h2><span class="small muted">Chosen on delivery orders; their collections show in the day report.</span></div>
            {ctx.canEdit && <button class="btn" onClick={() => setEdit('new')}>Add person</button>}
          </div>
          {riders.length === 0 ? <Empty>No delivery staff yet.</Empty> : (
            <table class="table">
              <thead><tr><th>Name</th><th>Phone</th><th /></tr></thead>
              <tbody>
                {riders.map((r) => (
                  <tr key={r.id} class={(ctx.canEdit ? 'click ' : '') + (r.active ? '' : 'off')} onClick={() => ctx.canEdit && setEdit(r)}>
                    <td>{r.name}</td><td class="tab">{r.phone}</td><td class="right">{!r.active && <span class="badge bad">Off</span>}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
          {edit && <RiderForm r={edit === 'new' ? undefined : edit} onClose={() => setEdit(null)} onSaved={() => { setEdit(null); load.reload() }} />}
        </div>
      )}
    </Loaded>
  )
}

function RiderForm({ r, onClose, onSaved }: { r?: RiderRow; onClose: () => void; onSaved: () => void }) {
  const ctx = useOutlet()
  const [name, setName] = useState(r?.name ?? '')
  const [phone, setPhone] = useState(r?.phone ?? '')
  const [active, setActive] = useState(r?.active ?? true)
  const x = useAction()
  const save = () => x.run(async () => {
    const p = phone.trim() ? cleanPhone(phone) : ''
    if (p === null) throw new Invalid('Enter a 10-digit mobile number, or leave it empty.', '10 अंकों का मोबाइल नंबर लिखें, या खाली छोड़ें।')
    await api.post(`${ctx.base}/riders`, { id: r?.id ?? null, name: name.trim(), phone: p, active })
    toast(r ? 'Saved' : 'Added')
    onSaved()
  })
  return (
    <Modal title={r ? 'Edit delivery person' : 'New delivery person'} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button><button class="btn" disabled={x.busy} onClick={() => void save()}>Save</button>
    </>}>
      <Field label="Name"><Input value={name} onValue={setName} maxLength={40} autoFocus /></Field>
      <Field label="Mobile number" hint="Optional"><Input value={phone} onValue={setPhone} type="tel" inputMode="tel" /></Field>
      <Check checked={active} onChange={setActive}>Active</Check>
      <ErrorBox error={x.error} />
    </Modal>
  )
}
