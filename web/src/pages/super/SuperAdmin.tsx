// DineX super admin: every restaurant, new sign-ups, outlet plan / expiry / add-ons / limits, admins, platform settings.
// Every change is audited on the server.

import { useEffect, useState } from 'preact/hooks'
import { useRoute } from 'preact-iso'
import { api, qs } from '../../api'
import { ago, cleanPhone, date } from '../../format'
import { useSession } from '../../session'
import type { AdminBusiness, AdminOutlet, PlatformAdmin, PlatformSettings } from '../../types'
import { BRAND } from '../../brand'
import { Copyright, UserMenu } from '../../ui/chrome'
import { Icon, type IconName } from '../../ui/icons'
import { act, Check, confirmDialog, Empty, ErrorBox, Field, Input, Invalid, Loaded, Modal, PageHead, Select, useAction, useLoad } from '../../ui/kit'

const BIZ_STATUS: [string, string][] = [['ACTIVE', 'Active'], ['PENDING', 'New sign-up (pending)'], ['STOPPED', 'Stopped']]
const OUTLET_STATUS: [string, string][] = [['TRIAL', 'Trial'], ['ACTIVE', 'Active'], ['SUSPENDED', 'Suspended']]
const ADDONS: [string, string][] = [['AI', 'AI assistant'], ['RECON', 'Payout check'], ['ONLINE', 'Online orders']]

export function SuperAdmin() {
  const s = useSession()
  const { params } = useRoute()
  const tab = (params.rest ?? '').split('/')[0] || 'businesses'
  const [menuOpen, setMenuOpen] = useState(false)
  useEffect(() => { setMenuOpen(false) }, [tab])
  if (!s.account.admin) return <div class="center"><div class="card"><p>This area is for DineX staff.</p><a href="/">Back</a></div></div>
  const first = s.businesses.flatMap((b) => b.outlets)[0]
  const NAV: [string, string, IconName][] = [['businesses', 'Restaurants', 'restaurant'], ['signups', 'New sign-ups', 'bell'], ['admins', `${BRAND.product} admins`, 'access'], ['settings', 'Settings', 'settings']]
  return (
    <div class="shell">
      <nav class={'side' + (menuOpen ? ' open' : '')} aria-label={`${BRAND.product} admin`}>
        <button class="x side-close" onClick={() => setMenuOpen(false)} aria-label="Close menu"><Icon name="close" /></button>
        <div class="brand"><img class="word" src="/logo.svg" alt={BRAND.product} /><img class="mark" src="/mark.svg" alt={BRAND.product} /></div>
        <div class="group">Admin</div>
        {NAV.map(([k, l, ic]) => <a key={k} href={`/admin/${k}`} class={tab === k ? 'on' : ''} title={l} aria-current={tab === k ? 'page' : undefined} onClick={() => setMenuOpen(false)}><Icon name={ic} /><span class="lbl">{l}</span></a>)}
        {first && <><div class="group">My restaurant</div><a href={`/o/${first.id}/overview`} title="Open back office"><Icon name="overview" /><span class="lbl">Open back office</span></a></>}
      </nav>
      {menuOpen && <div class="scrim" onClick={() => setMenuOpen(false)} />}
      <div class="main-col">
        <header class="topbar"><button class="x menu-btn" onClick={() => setMenuOpen(true)} aria-label="Menu"><Icon name="hamburger" size={20} /></button><b class="grow">{BRAND.product} admin</b><UserMenu name={s.account.name || s.account.phone} phone={s.account.phone} role="Admin" onSignOut={() => void s.signOut()} /></header>
        <main class="main">
          {tab === 'businesses' && <Businesses status={null} />}
          {tab === 'signups' && <Businesses status="PENDING" />}
          {tab === 'admins' && <Admins />}
          {tab === 'settings' && <Settings />}
          {!['businesses', 'signups', 'admins', 'settings'].includes(tab) && <Businesses status={null} />}
        </main>
        <Copyright />
      </div>
    </div>
  )
}

function Businesses({ status }: { status: string | null }) {
  const load = useLoad(() => api.get<AdminBusiness[]>('/v1/admin/businesses' + qs({ status })), [status])
  const [q, setQ] = useState('')
  const [creating, setCreating] = useState(false)
  const [editOutlet, setEditOutlet] = useState<AdminOutlet | null>(null)
  const [editBiz, setEditBiz] = useState<AdminBusiness | null>(null)
  const needle = q.trim().toLowerCase()
  return (
    <>
      <PageHead title={status ? 'New sign-ups' : 'Restaurants'} sub={status ? 'Restaurants that signed themselves up. Approve to keep them running after the trial, or stop them.' : 'Every restaurant on DineX.'}>
        <Input value={q} onValue={setQ} placeholder="Search name, city, phone" />
        {!status && <button class="btn" onClick={() => setCreating(true)}>New restaurant</button>}
      </PageHead>
      <Loaded load={load}>{(list) => {
        const shown = list.filter((b) => !needle || [b.name, b.city, b.ownerPhone, b.ownerName].some((x) => x.toLowerCase().includes(needle)))
        if (!shown.length) return <Empty>{status ? 'No new sign-ups.' : 'No restaurants yet.'}</Empty>
        return (
          <div class="stack">
            {shown.map((b) => (
              <div class="card flush" key={b.id}>
                <div class="card-head">
                  <div class="grow">
                    <h2>{b.name} <span class={'badge ' + (b.status === 'ACTIVE' ? 'ok' : b.status === 'PENDING' ? 'run' : 'bad')}>{b.status.toLowerCase()}</span></h2>
                    <div class="small muted">{b.city || '—'} · owner {b.ownerName || '—'} {b.ownerPhone} · {b.source === 'SIGNUP' ? 'signed up' : 'created by DineX'} {date(b.createdAt)}{b.note ? ' · ' + b.note : ''}</div>
                  </div>
                  {b.status === 'PENDING' && <button class="btn ok small" onClick={() => void act(() => api.post(`/v1/admin/businesses/${b.id}/status`, { status: 'ACTIVE', note: 'approved' }), 'Approved').then(load.reload)}>Approve</button>}
                  <button class="btn ghost small" onClick={() => setEditBiz(b)}>Status</button>
                </div>
                <div class="scroll">
                  <table class="table">
                    <thead><tr><th>Outlet</th><th>Status</th><th>Plan</th><th>Valid till</th><th>Add-ons</th><th class="right">Devices</th><th>Last seen</th><th class="right">AI this month</th><th /></tr></thead>
                    <tbody>{b.outlets.map((o) => (
                      <tr key={o.id}>
                        <td>{o.name}</td>
                        <td><span class={'badge ' + (o.status === 'ACTIVE' ? 'ok' : o.status === 'TRIAL' ? 'run' : 'bad')}>{o.status.toLowerCase()}</span></td>
                        <td>{o.plan}</td>
                        <td>{o.planExpires ?? '—'}</td>
                        <td>{o.addons || '—'}</td>
                        <td class="right num">{o.devices} / {o.maxDevices}</td>
                        <td>{ago(o.lastSeen)}</td>
                        <td class="right num">{o.aiUsed} / {o.aiCap}</td>
                        <td class="right"><button class="btn ghost small" onClick={() => setEditOutlet(o)}>Change</button></td>
                      </tr>
                    ))}</tbody>
                  </table>
                </div>
              </div>
            ))}
          </div>
        )
      }}</Loaded>
      {creating && <NewBusiness onClose={() => setCreating(false)} onDone={() => { setCreating(false); load.reload() }} />}
      {editOutlet && <OutletPlan o={editOutlet} onClose={() => setEditOutlet(null)} onDone={() => { setEditOutlet(null); load.reload() }} />}
      {editBiz && <BizStatus b={editBiz} onClose={() => setEditBiz(null)} onDone={() => { setEditBiz(null); load.reload() }} />}
    </>
  )
}

function NewBusiness({ onClose, onDone }: { onClose: () => void; onDone: () => void }) {
  const [f, setF] = useState({ name: '', city: '', ownerPhone: '', ownerName: '', outletName: '', plan: 'TRIAL', planExpires: '' })
  const set = (k: keyof typeof f) => (v: string) => setF({ ...f, [k]: v })
  const a = useAction()
  const save = () => a.run(async () => {
    const phone = cleanPhone(f.ownerPhone)
    if (!phone) throw new Invalid("Enter the owner's 10-digit mobile number.")
    await api.post('/v1/admin/businesses', { ...f, ownerPhone: phone, planExpires: f.planExpires || null })
    onDone()
  }, 'Restaurant created. The owner can now sign in with their phone.')
  return (
    <Modal title="New restaurant" onClose={onClose} foot={<><button class="btn ghost" onClick={onClose}>Cancel</button><button class="btn" disabled={a.busy || !f.name.trim()} onClick={() => void save()}>Create</button></>}>
      <div class="grid2">
        <Field label="Restaurant / brand"><Input value={f.name} onValue={set('name')} maxLength={80} autoFocus /></Field>
        <Field label="City"><Input value={f.city} onValue={set('city')} maxLength={40} /></Field>
        <Field label="Owner mobile"><Input value={f.ownerPhone} onValue={set('ownerPhone')} type="tel" inputMode="tel" /></Field>
        <Field label="Owner name"><Input value={f.ownerName} onValue={set('ownerName')} maxLength={60} /></Field>
        <Field label="First outlet" hint="Empty: same as the restaurant name"><Input value={f.outletName} onValue={set('outletName')} maxLength={60} /></Field>
        <Field label="Plan name" hint="TRIAL starts a trial"><Input value={f.plan} onValue={(v) => set('plan')(v.toUpperCase())} maxLength={30} /></Field>
        <Field label="Valid till" hint="Empty: the default trial length"><Input type="date" value={f.planExpires} onValue={set('planExpires')} /></Field>
      </div>
      <ErrorBox error={a.error} />
    </Modal>
  )
}

function BizStatus({ b, onClose, onDone }: { b: AdminBusiness; onClose: () => void; onDone: () => void }) {
  const [status, setStatus] = useState(b.status)
  const [note, setNote] = useState(b.note)
  const a = useAction()
  const save = () => a.run(async () => {
    if (status === 'STOPPED' && !(await confirmDialog(`Stop ${b.name}?`, <p>All its outlets stop working: no billing on any device until you make it active again.</p>, 'Stop'))) return
    await api.post(`/v1/admin/businesses/${b.id}/status`, { status, note: note.trim() })
    onDone()
  }, 'Saved')
  return (
    <Modal title={b.name} onClose={onClose} foot={<><button class="btn ghost" onClick={onClose}>Cancel</button><button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button></>}>
      <Field label="Status"><Select value={status} onValue={setStatus} options={BIZ_STATUS} /></Field>
      <Field label="Note (only DineX sees it)"><Input value={note} onValue={setNote} maxLength={200} /></Field>
      <ErrorBox error={a.error} />
    </Modal>
  )
}

function OutletPlan({ o, onClose, onDone }: { o: AdminOutlet; onClose: () => void; onDone: () => void }) {
  const [status, setStatus] = useState(o.status)
  const [plan, setPlan] = useState(o.plan)
  const [expires, setExpires] = useState(o.planExpires ?? '')
  const [addons, setAddons] = useState(new Set(o.addons.split(',').map((x) => x.trim()).filter(Boolean)))
  const [maxDevices, setMaxDevices] = useState(String(o.maxDevices))
  const [aiCap, setAiCap] = useState(String(o.aiCap))
  const [note, setNote] = useState(o.note)
  const a = useAction()
  const extendTo = (days: number) => {
    const base = expires && new Date(expires) > new Date() ? new Date(expires) : new Date()
    base.setDate(base.getDate() + days)
    setExpires(base.toISOString().slice(0, 10))
  }
  const save = () => a.run(async () => {
    const md = Number(maxDevices), cap = Number(aiCap)
    if (!Number.isInteger(md) || md < 1 || md > 200) throw new Invalid('Devices must be 1 to 200.')
    if (!Number.isInteger(cap) || cap < 0 || cap > 100000) throw new Invalid('AI questions per month must be 0 to 1,00,000.')
    if (status === 'SUSPENDED' && o.status !== 'SUSPENDED' && !(await confirmDialog(`Suspend ${o.name}?`, <p>Its devices stop billing at once.</p>, 'Suspend'))) return
    await api.post(`/v1/admin/outlets/${o.id}/plan`, {
      status, plan: plan.trim(), planExpires: expires, addons: [...addons].join(','), maxDevices: md, aiMonthlyCap: cap, note: note.trim(),
    })
    onDone()
  }, 'Saved')
  return (
    <Modal title={o.name} onClose={onClose} foot={<><button class="btn ghost" onClick={onClose}>Cancel</button><button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button></>}>
      <div class="grid2">
        <Field label="Status"><Select value={status} onValue={setStatus} options={OUTLET_STATUS} /></Field>
        <Field label="Plan name"><Input value={plan} onValue={(v) => setPlan(v.toUpperCase())} maxLength={30} /></Field>
        <Field label="Valid till"><Input type="date" value={expires} onValue={setExpires} /></Field>
        <div class="field"><span>Extend</span><div class="row">{[[30, '+1 month'], [90, '+3 months'], [365, '+1 year']].map(([d, l]) =>
          <button key={l} type="button" class="btn ghost small" onClick={() => extendTo(d as number)}>{l}</button>)}</div></div>
        <Field label="Max devices"><Input value={maxDevices} onValue={setMaxDevices} inputMode="numeric" /></Field>
        <Field label="AI questions per month"><Input value={aiCap} onValue={setAiCap} inputMode="numeric" /></Field>
      </div>
      <div class="field"><span>Add-ons</span><div class="row">{ADDONS.map(([k, l]) =>
        <Check key={k} checked={addons.has(k)} onChange={(on) => { const n = new Set(addons); if (on) n.add(k); else n.delete(k); setAddons(n) }}>{l}</Check>)}</div></div>
      <Field label="Note (only DineX sees it)"><Input value={note} onValue={setNote} maxLength={200} /></Field>
      <ErrorBox error={a.error} />
    </Modal>
  )
}

function Admins() {
  const load = useLoad(() => api.get<PlatformAdmin[]>('/v1/admin/admins'), [])
  const [phone, setPhone] = useState('')
  const [name, setName] = useState('')
  const a = useAction()
  const add = () => a.run(async () => {
    const p = cleanPhone(phone)
    if (!p) throw new Invalid('Enter a 10-digit mobile number.')
    await api.post('/v1/admin/admins', { phone: p, name: name.trim() })
    setPhone(''); setName(''); load.reload()
  }, 'Added')
  return (
    <>
      <PageHead title="DineX admins" sub="People who can see and manage every restaurant. They sign in with their phone." />
      <div class="card stack" style={{ marginBottom: 14 }}>
        <div class="row top">
          <Field label="Mobile" class="grow"><Input value={phone} onValue={setPhone} type="tel" inputMode="tel" /></Field>
          <Field label="Name" class="grow"><Input value={name} onValue={setName} maxLength={60} onEnter={() => void add()} /></Field>
          <button class="btn" style={{ marginTop: 22 }} disabled={a.busy} onClick={() => void add()}>Add admin</button>
        </div>
        <ErrorBox error={a.error} />
      </div>
      <Loaded load={load}>{(list) => (
        <div class="card flush"><table class="table">
          <thead><tr><th>Mobile</th><th>Name</th><th /></tr></thead>
          <tbody>{list.map((x) => (
            <tr key={x.phone}><td class="num">{x.phone}</td><td>{x.name}</td>
              <td class="right">{x.fromServer ? <span class="badge grey">set on the server</span> :
                <button class="link danger" onClick={async () => { if (await confirmDialog(`Remove ${x.name || x.phone} as DineX admin?`)) void act(() => api.del(`/v1/admin/admins/${x.phone}`), 'Removed').then(load.reload) }}>Remove</button>}</td></tr>
          ))}</tbody>
        </table></div>
      )}</Loaded>
    </>
  )
}

function Settings() {
  const load = useLoad(() => api.get<PlatformSettings>('/v1/admin/settings'), [])
  return (
    <>
      <PageHead title="Settings" />
      <Loaded load={load}>{(s) => <SettingsForm s={s} onSaved={load.reload} />}</Loaded>
    </>
  )
}

function SettingsForm({ s, onSaved }: { s: PlatformSettings; onSaved: () => void }) {
  const [signup, setSignup] = useState(s.signupEnabled)
  const [days, setDays] = useState(String(s.trialDays))
  const a = useAction()
  const save = () => a.run(async () => {
    const d = Number(days)
    if (!Number.isInteger(d) || d < 1 || d > 90) throw new Invalid('Trial length must be 1 to 90 days.')
    await api.post('/v1/admin/settings', { signupEnabled: signup, trialDays: d })
    onSaved()
  }, 'Saved')
  return (
    <div class="card stack" style={{ maxWidth: 520 }}>
      <Check checked={signup} onChange={setSignup}>Restaurants can sign themselves up</Check>
      <Field label="Trial length (days)"><Input value={days} onValue={setDays} inputMode="numeric" /></Field>
      <ErrorBox error={a.error} />
      <div><button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button></div>
    </div>
  )
}
