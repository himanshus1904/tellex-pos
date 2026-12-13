// Browser screens registered as devices (browser counter, kitchen screen, order-ready display): the device cookie,
// staff PIN sign-in, idle lock, and manager approval for actions a cashier may not do alone.

import { createContext } from 'preact'
import type { ComponentChildren } from 'preact'
import { useCallback, useContext, useEffect, useRef, useState } from 'preact/hooks'
import { api, ApiError, DEVICE_OUT, STAFF_OUT } from '../../api'
import type { ApproveRes, DeviceHello, DeviceRegisterRes, StaffBrief, StaffLoginRes } from '../../types'
import { ErrorBox, errText, Field, Input, Modal, useAction } from '../../ui/kit'
import { stopLive, useLive } from '../../live'
import { applyTheme, rememberedTheme, rememberTheme } from '../../theme'
import '../../styles/pos.css'

export interface DeviceSession {
  hello: DeviceHello
  staff: StaffBrief | null
  perms: Set<string>
  can: (perm: string) => boolean
  lock: () => Promise<void>
  refresh: () => Promise<void>
}

const Ctx = createContext<DeviceSession | null>(null)
export function useDevice(): DeviceSession {
  const d = useContext(Ctx)
  if (!d) throw new Error('no device')
  return d
}

export const KIND_HOME: Record<string, string> = { POS_WEB: '/pos', KITCHEN: '/kitchen', DISPLAY: '/display' }

/** Registers this browser with a code from the website. Returns the device kind. */
export async function registerBrowser(code: string): Promise<DeviceRegisterRes> {
  const name = navigator.userAgent.includes('Windows') ? 'Windows PC' : navigator.userAgent.includes('Android') ? 'Android browser' : 'Browser'
  return api.post<DeviceRegisterRes>('/v1/devices/register', { code: code.trim().toUpperCase(), name, platform: 'web', appVersion: '3.0.0' }, { web: true })
}

/**
 * Loads the device; shows the code form when this browser is not registered (or was removed), and the PIN screen when
 * [needsStaff] and nobody is signed in. Locks after the outlet's idle minutes.
 */
export function DeviceGate({ kinds, needsStaff, children }: { kinds: string[]; needsStaff: boolean; children: ComponentChildren }) {
  const [hello, setHello] = useState<DeviceHello | null>(null)
  const [state, setState] = useState<'loading' | 'unregistered' | 'wrongKind' | 'ready' | 'error'>('loading')
  // this screen belongs to one restaurant: show its last colour before the first paint, then the server's current one
  useState(() => { applyTheme(rememberedTheme()) })
  const [error, setError] = useState<unknown>(null)

  const load = useCallback(async () => {
    try {
      const h = await api.get<DeviceHello>('/v1/device/hello2', { quietAuth: true })
      setHello(h)
      setState(kinds.includes(h.kind) ? 'ready' : 'wrongKind')
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) { applyTheme(null); rememberTheme(null); setState('unregistered') }
      else { setError(e); setState('error') }
    }
  }, [kinds.join(',')]) // eslint-disable-line react-hooks/exhaustive-deps

  useEffect(() => { void load() }, [load])
  const themeKey = JSON.stringify(hello?.theme ?? null)
  useEffect(() => {
    if (!hello) return
    applyTheme(hello.theme); rememberTheme(hello.theme)
    return () => { applyTheme(null) }
  }, [themeKey, !!hello]) // eslint-disable-line react-hooks/exhaustive-deps
  useLive(state === 'ready' ? '/v1/live' : null, ['theme'], () => { void load() })
  useEffect(() => {
    const out = () => { stopLive(); setState('unregistered') }
    const staffOut = () => { void load() }
    window.addEventListener(DEVICE_OUT, out)
    window.addEventListener(STAFF_OUT, staffOut)
    return () => { window.removeEventListener(DEVICE_OUT, out); window.removeEventListener(STAFF_OUT, staffOut) }
  }, [load])

  const lock = useCallback(async () => {
    try { await api.post('/v1/device/logout', {}) } catch { /* locking anyway */ }
    await load()
  }, [load])

  if (state === 'loading') return <div class="loading" style={{ minHeight: '100vh' }}><div class="spinner" /></div>
  if (state === 'error') return <div class="center"><div class="card stack"><ErrorBox error={error} /><button class="btn" onClick={() => void load()}>Try again</button></div></div>
  if (state === 'unregistered') return <CodeForm onDone={(r) => { window.location.assign(KIND_HOME[r.kind] ?? '/pos') }} />
  if (state === 'wrongKind' && hello) {
    const home = KIND_HOME[hello.kind]
    return <div class="center"><div class="card stack"><h1>{hello.label} · {hello.outletName}</h1>
      <p>This browser is set up as a different screen.</p>
      {home ? <a class="btn" href={home}>Open it</a> : <p class="muted">Use the DineX app on this device.</p>}</div></div>
  }
  const h = hello!
  if (!h.entitlement.usable) return <div class="center"><div class="card stack"><h1>{h.outletName}</h1><div class="warn">{h.entitlement.reason || 'This outlet cannot bill right now.'}</div><button class="btn ghost" onClick={() => void load()}>Check again</button></div></div>
  if (needsStaff && !h.staff) return <PinScreen hello={h} onDone={load} />
  const perms = new Set(h.perms)
  const value: DeviceSession = { hello: h, staff: h.staff, perms, can: (p) => perms.has(p), lock, refresh: load }
  return (
    <Ctx.Provider value={value}>
      {needsStaff && <IdleLock minutes={h.idleLockMinutes} onLock={lock} />}
      {children}
      <ApprovalHost />
    </Ctx.Provider>
  )
}

export function CodeForm({ onDone }: { onDone: (r: DeviceRegisterRes) => void }) {
  const [code, setCode] = useState(new URLSearchParams(window.location.search).get('code') ?? '')
  const a = useAction()
  const go = () => a.run(async () => onDone(await registerBrowser(code)))
  return (
    <div class="center">
      <form class="card stack" onSubmit={(e) => { e.preventDefault(); void go() }}>
        <div class="logo"><img src="/logo.svg" alt="DineX" /></div>
        <h1>Set up this screen</h1>
        <p class="muted">In the website open Devices → Add device, choose the screen type, and type the 8-character code here (or open the link it shows).</p>
        <Field label="Code"><Input class="code" value={code} onValue={(v) => setCode(v.toUpperCase().replace(/[^A-Z0-9-]/g, '').slice(0, 9))} autoFocus /></Field>
        <ErrorBox error={a.error} />
        <button class="btn big block" disabled={a.busy || code.replace('-', '').length !== 8}>Set up</button>
      </form>
    </div>
  )
}

function PinScreen({ hello, onDone }: { hello: DeviceHello; onDone: () => Promise<void> }) {
  const [staff, setStaff] = useState<StaffBrief[] | null>(null)
  const [who, setWho] = useState<StaffBrief | null>(null)
  const [pin, setPin] = useState('')
  const [err, setErr] = useState<unknown>(null)
  const busy = useRef(false)
  useEffect(() => { api.get<StaffBrief[]>('/v1/device/staff').then(setStaff, setErr) }, [])
  const submit = async (p: string) => {
    if (!who || busy.current) return
    busy.current = true
    try {
      await api.post<StaffLoginRes>('/v1/device/login', { staffId: who.id, pin: p }, { web: true, quietAuth: true })
      await onDone()
    } catch (e) { setErr(e); setPin('') } finally { busy.current = false }
  }
  const press = (d: string) => {
    if (d === '⌫') { setPin(pin.slice(0, -1)); return }
    const p = (pin + d).slice(0, 6)
    setPin(p)
    setErr(null)
  }
  return (
    <div class="center">
      <div class="card stack" style={{ maxWidth: 460 }}>
        <div class="logo"><img src="/mark.svg" alt="" />{hello.outletName} <span class="badge grey">{hello.label}</span></div>
        {!who ? (
          <>
            <h1>Who is working?</h1>
            {staff === null && !err && <div class="loading"><div class="spinner" /></div>}
            {staff && staff.length === 0 && <p class="muted">No staff with a PIN yet. Add staff and their PINs in the website: Staff & PINs.</p>}
            <div class="grid3">{(staff ?? []).map((s) => <button key={s.id} class="btn ghost big" onClick={() => { setWho(s); setPin(''); setErr(null) }}>{s.name}</button>)}</div>
            <ErrorBox error={err} />
          </>
        ) : (
          <>
            <h1>{who.name}, enter your PIN</h1>
            <div class="bigcode" aria-label="PIN">{pin.replace(/./g, '●') || ' '}</div>
            <ErrorBox error={err} />
            <div class="grid3" style={{ gridTemplateColumns: 'repeat(3, 1fr)' }}>
              {['1', '2', '3', '4', '5', '6', '7', '8', '9', '⌫', '0', 'OK'].map((d) =>
                <button key={d} class={'btn big ' + (d === 'OK' ? '' : 'ghost')} disabled={d === 'OK' && pin.length < 4}
                  onClick={() => d === 'OK' ? void submit(pin) : press(d)}>{d}</button>)}
            </div>
            <PinKeys onDigit={press} onEnter={() => { if (pin.length >= 4) void submit(pin) }} />
            <button class="link" onClick={() => setWho(null)}>Not {who.name}?</button>
          </>
        )}
      </div>
    </div>
  )
}

function PinKeys({ onDigit, onEnter }: { onDigit: (d: string) => void; onEnter: () => void }) {
  useEffect(() => {
    const k = (e: KeyboardEvent) => {
      if (/^\d$/.test(e.key)) onDigit(e.key)
      else if (e.key === 'Backspace') onDigit('⌫')
      else if (e.key === 'Enter') onEnter()
    }
    window.addEventListener('keydown', k)
    return () => window.removeEventListener('keydown', k)
  }, [onDigit, onEnter])
  return null
}

/** Signs the staff member out after [minutes] without a tap, click or key. */
function IdleLock({ minutes, onLock }: { minutes: number; onLock: () => void }) {
  useEffect(() => {
    if (!minutes || minutes <= 0) return
    let last = Date.now()
    const touch = () => { last = Date.now() }
    const ev = ['pointerdown', 'keydown', 'wheel', 'touchstart']
    ev.forEach((e) => window.addEventListener(e, touch, { passive: true }))
    const t = window.setInterval(() => { if (Date.now() - last > minutes * 60_000) onLock() }, 15_000)
    return () => { ev.forEach((e) => window.removeEventListener(e, touch)); window.clearInterval(t) }
  }, [minutes, onLock])
  return null
}

// ---------------------------------------------------------------- manager approval

type AskApproval = { perm: string; reason: string; resolve: (approval: string | null) => void }
let askApproval: ((a: AskApproval | null) => void) | null = null

/**
 * Runs [fn]; if the server answers that a manager must approve, asks for a manager's PIN on this screen and runs [fn]
 * again with the one-time approval. Resolves undefined when the cashier cancels.
 */
export async function withApproval<T>(fn: (approval: string | null) => Promise<T>): Promise<T | undefined> {
  try {
    return await fn(null)
  } catch (e) {
    if (!(e instanceof ApiError) || e.code !== 'APPROVAL_NEEDED' || !e.perm || !askApproval) throw e
    const approval = await new Promise<string | null>((resolve) => askApproval?.({ perm: e.perm, reason: e.message, resolve }))
    if (!approval) return undefined
    return await fn(approval)
  }
}

function ApprovalHost() {
  const [ask, setAsk] = useState<AskApproval | null>(null)
  useEffect(() => { askApproval = setAsk; return () => { askApproval = null } }, [])
  if (!ask) return null
  return <ApprovalModal ask={ask} done={(a) => { ask.resolve(a); setAsk(null) }} />
}

function ApprovalModal({ ask, done }: { ask: AskApproval; done: (approval: string | null) => void }) {
  const [list, setList] = useState<StaffBrief[] | null>(null)
  const [who, setWho] = useState('')
  const [pin, setPin] = useState('')
  const a = useAction()
  useEffect(() => {
    api.get<StaffBrief[]>('/v1/device/approvers?perm=' + encodeURIComponent(ask.perm)).then((l) => { setList(l); setWho(l[0]?.id ?? '') }, (e) => a.setError(e))
  }, [ask.perm]) // eslint-disable-line react-hooks/exhaustive-deps
  const go = () => a.run(async () => {
    const r = await api.post<ApproveRes>('/v1/device/approve', { approverId: who, pin, perm: ask.perm }, { quietAuth: true })
    done(r.approval)
  })
  return (
    <Modal title="Manager approval" onClose={() => done(null)} foot={<>
      <button class="btn ghost" onClick={() => done(null)}>Cancel</button>
      <button class="btn" disabled={a.busy || !who || pin.length < 4} onClick={() => void go()}>Approve</button>
    </>}>
      <p>{ask.reason}</p>
      {list && list.length === 0 && <div class="warn">Nobody who may approve this has a PIN. Ask the owner.</div>}
      {list && list.length > 0 && (
        <>
          <Field label="Manager">
            <select class="select" value={who} onChange={(e) => setWho(e.currentTarget.value)}>{list.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}</select>
          </Field>
          <Field label="Their PIN"><Input type="password" inputMode="numeric" value={pin} onValue={(v) => setPin(v.replace(/\D/g, '').slice(0, 6))} autoFocus onEnter={() => void go()} /></Field>
        </>
      )}
      <ErrorBox error={a.error} />
    </Modal>
  )
}

/** Error text for a small inline message. */
export const msg = (e: unknown) => errText(e).en
