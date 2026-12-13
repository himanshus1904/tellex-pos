// Small shared UI pieces. Every action button goes through useAction, so a double click never sends twice and
// errors are shown the same way everywhere (English, plus Hindi when the server gives it).

import type { ComponentChildren } from 'preact'
import { useCallback, useEffect, useRef, useState } from 'preact/hooks'
import qrcode from 'qrcode-generator'
import { ApiError } from '../api'
import { parseRupees, rupees } from '../format'
import { Icon, type IconName } from './icons'

// ---------------------------------------------------------------- toasts and confirm dialogs (global)

type Toast = { id: number; text: string; kind: '' | 'ok' | 'bad' }
type Ask = { title: string; body?: ComponentChildren; yes: string; danger?: boolean; resolve: (ok: boolean) => void }
let toastSet: ((f: (t: Toast[]) => Toast[]) => void) | null = null
let askSet: ((a: Ask | null) => void) | null = null
let toastNo = 0

export function toast(text: string, kind: Toast['kind'] = 'ok') {
  const id = ++toastNo
  toastSet?.((t) => [...t.slice(-3), { id, text, kind }])
  window.setTimeout(() => toastSet?.((t) => t.filter((x) => x.id !== id)), kind === 'bad' ? 6000 : 3000)
}

/** Asks before something that cannot be undone. Resolves true when confirmed. */
export function confirmDialog(title: string, body?: ComponentChildren, yes = 'Yes', danger = true): Promise<boolean> {
  return new Promise((resolve) => askSet ? askSet({ title, body, yes, danger, resolve }) : resolve(window.confirm(title)))
}

export function Overlays() {
  const [toasts, setToasts] = useState<Toast[]>([])
  const [ask, setAsk] = useState<Ask | null>(null)
  useEffect(() => { toastSet = setToasts; askSet = setAsk; return () => { toastSet = null; askSet = null } }, [])
  const answer = (ok: boolean) => { ask?.resolve(ok); setAsk(null) }
  return (
    <>
      <div class="toasts" role="status" aria-live="polite">
        {toasts.map((t) => <div key={t.id} class={'toast ' + t.kind}>{t.kind === 'ok' && <Icon name="done" />}{t.kind === 'bad' && <Icon name="alert" />}{t.text}</div>)}
      </div>
      {ask && (
        <Modal title={ask.title} onClose={() => answer(false)} foot={<>
          <button class="btn ghost" onClick={() => answer(false)}>Cancel</button>
          <button class={'btn ' + (ask.danger ? 'danger' : '')} onClick={() => answer(true)} autoFocus>{ask.yes}</button>
        </>}>
          {ask.body ?? <p class="muted">This cannot be undone.</p>}
        </Modal>
      )}
    </>
  )
}

// ---------------------------------------------------------------- errors

/** A check failed in the page itself (before calling the server); its text is shown as is. */
export class Invalid extends Error {
  constructor(message: string, public hi = '') { super(message) }
}

export function errText(e: unknown): { en: string; hi: string } {
  if (e instanceof ApiError || e instanceof Invalid) return { en: e.message, hi: e.hi }
  if (e instanceof Error) return { en: 'Something went wrong. Please try again.', hi: '' }
  return { en: String(e), hi: '' }
}

export function ErrorBox({ error }: { error: unknown }) {
  if (!error) return null
  const t = errText(error)
  return <div class="err" role="alert">{t.en}{t.hi && <span class="hi">{t.hi}</span>}</div>
}

// ---------------------------------------------------------------- data loading

export type Load<T> = { data: T | undefined; error: unknown; loading: boolean; reload: () => void; set: (t: T) => void }

/**
 * Loads [fn] when [deps] change; [reload] loads again keeping the current data on screen. A slow old answer never
 * overwrites a newer one.
 */
export function useLoad<T>(fn: () => Promise<T>, deps: unknown[]): Load<T> {
  const [data, setData] = useState<T | undefined>(undefined)
  const [error, setError] = useState<unknown>(null)
  const [loading, setLoading] = useState(true)
  const seq = useRef(0)
  const f = useRef(fn)
  f.current = fn
  const reload = useCallback(() => {
    const n = ++seq.current
    setLoading(true)
    f.current().then(
      (d) => { if (n === seq.current) { setData(d); setError(null); setLoading(false) } },
      (e) => { if (n === seq.current) { setError(e); setLoading(false) } },
    )
  }, [])
  useEffect(() => { setData(undefined); reload() }, deps) // eslint-disable-line react-hooks/exhaustive-deps
  return { data, error, loading, reload, set: setData }
}

/** Shows placeholder shapes while loading, the error, or the content once loaded. */
export function Loaded<T>({ load, children }: { load: Load<T>; children: (d: T) => ComponentChildren }) {
  if (load.data === undefined) {
    if (load.error) return <div class="stack"><ErrorBox error={load.error} /><div><button class="btn ghost" onClick={load.reload}>Try again</button></div></div>
    return <Skeletons />
  }
  return <>{load.error ? <ErrorBox error={load.error} /> : null}{children(load.data)}</>
}

/** Runs an action once at a time; [error] keeps the last failure for showing near the button. */
export function useAction() {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<unknown>(null)
  const running = useRef(false)
  const run = useCallback(async <T,>(fn: () => Promise<T>, done?: string): Promise<T | undefined> => {
    if (running.current) return undefined
    running.current = true
    setBusy(true); setError(null)
    try {
      const r = await fn()
      if (done) toast(done)
      return r
    } catch (e) {
      setError(e)
      return undefined
    } finally {
      running.current = false
      setBusy(false)
    }
  }, [])
  return { busy, error, run, setError }
}

/** Runs an action from a table row etc. where there is no place for an inline error: failures become a red toast. */
export async function act<T>(fn: () => Promise<T>, done?: string): Promise<T | undefined> {
  try {
    const r = await fn()
    if (done) toast(done)
    return r
  } catch (e) {
    toast(errText(e).en, 'bad')
    return undefined
  }
}

// ---------------------------------------------------------------- layout

export function Modal(props: { title: string; onClose: () => void; children: ComponentChildren; foot?: ComponentChildren; wide?: boolean }) {
  useEffect(() => {
    const k = (e: KeyboardEvent) => { if (e.key === 'Escape') props.onClose() }
    window.addEventListener('keydown', k)
    return () => window.removeEventListener('keydown', k)
  }, [props.onClose])
  return (
    <div class="backdrop" onMouseDown={(e) => { if (e.target === e.currentTarget) props.onClose() }}>
      <div class={'modal' + (props.wide ? ' wide' : '')} role="dialog" aria-modal="true" aria-label={props.title}>
        <div class="modal-head"><h2>{props.title}</h2><button class="x" onClick={props.onClose} aria-label="Close"><Icon name="close" /></button></div>
        <div class="modal-body">{props.children}</div>
        {props.foot && <div class="modal-foot">{props.foot}</div>}
      </div>
    </div>
  )
}

export function PageHead({ title, sub, children }: { title: string; sub?: ComponentChildren; children?: ComponentChildren }) {
  return (
    <div class="page-head">
      <div class="grow"><h1>{title}</h1>{sub && <p class="muted">{sub}</p>}</div>
      {children && <div class="row">{children}</div>}
    </div>
  )
}

export function Tabs<K extends string>({ tabs, on, set }: { tabs: [K, string][]; on: K; set: (k: K) => void }) {
  return <div class="tabs" role="tablist">{tabs.map(([k, label]) => <button key={k} role="tab" aria-selected={k === on} class={k === on ? 'on' : ''} onClick={() => set(k)}>{label}</button>)}</div>
}

/** Nothing here yet: an icon, one line (the children), and optionally the one action that fills it. */
export const Empty = ({ children, icon = 'search', title, action }: { children?: ComponentChildren; icon?: IconName; title?: string; action?: ComponentChildren }) => (
  <div class="empty"><div class="empty-icon"><Icon name={icon} size={22} /></div>{title && <b>{title}</b>}{children && <div>{children}</div>}{action && <div class="mt2">{action}</div>}</div>
)
export const Veg = ({ veg }: { veg: boolean }) => <span class={veg ? 'veg' : 'nonveg'} title={veg ? 'Veg' : 'Non-veg'} />

// ---------------------------------------------------------------- inputs

type FieldProps = { label: string; hint?: ComponentChildren; children: ComponentChildren; class?: string }
export const Field = ({ label, hint, children, class: c }: FieldProps) => (
  <label class={'field ' + (c ?? '')}><span>{label}</span>{children}{hint && <span class="hint">{hint}</span>}</label>
)

type InputProps = {
  value: string; onValue: (v: string) => void; class?: string; type?: string; placeholder?: string; autoFocus?: boolean
  inputMode?: 'text' | 'numeric' | 'decimal' | 'tel' | 'email' | 'search'; autoComplete?: string; maxLength?: number; required?: boolean
  disabled?: boolean; id?: string; min?: string | number; max?: string | number; step?: string; onEnter?: () => void
  /** Text shown inside the box before the value, for example "+91" or "₹". */
  prefix?: string
  /** An icon inside the box before the value (for example a search icon). */
  icon?: IconName
  'data-testid'?: string
}
export function Input({ value, onValue, class: c, onEnter, prefix, icon, ...rest }: InputProps) {
  // Preact 11 types <input> attributes per "type"; these props are all valid for every type used here
  const input = <input {...(rest as Record<string, unknown>)} class={'input ' + (c ?? '')} value={value} onInput={(e) => onValue(e.currentTarget.value)}
    onKeyDown={onEnter ? (e) => { if (e.key === 'Enter') { e.preventDefault(); onEnter() } } : undefined} />
  if (!prefix && !icon) return input
  return <div class="input-wrap">{prefix ? <span class="pre">{prefix}</span> : <Icon name={icon!} />}{input}</div>
}

/**
 * Rupee amount bound to paise. Shows what the user types while typing; [onPaise] gets null while the text is not a
 * valid amount.
 */
export function MoneyInput({ paise, onPaise, placeholder, autoFocus, disabled }: {
  paise: number | null; onPaise: (p: number | null) => void; placeholder?: string; autoFocus?: boolean; disabled?: boolean
}) {
  const [text, setText] = useState(paise === null ? '' : rupees(paise))
  // Show what was typed while it still means the current amount; otherwise the amount was changed from outside
  // ("fill balance", a reset) and that is shown. Worked out while rendering, so fast typing can never be overwritten.
  const typed = text.trim() === '' ? null : parseRupees(text)
  const value = typed === paise ? text : paise === null ? '' : rupees(paise)
  const bad = value.trim() !== '' && parseRupees(value) === null
  return (
    <input class={'input num' + (bad ? ' bad' : '')} inputMode="decimal" value={value} placeholder={placeholder ?? "0.00"} autoFocus={autoFocus} disabled={disabled}
      onInput={(e) => {
        const t = e.currentTarget.value
        setText(t)
        onPaise(t.trim() === '' ? null : parseRupees(t))
      }} />
  )
}

export function Select<T extends string>({ value, onValue, options, disabled, label }: {
  value: T; onValue: (v: T) => void; options: [T, string][]; disabled?: boolean; label?: string
}) {
  return (
    <select class="select" value={value} disabled={disabled} aria-label={label} onChange={(e) => onValue(e.currentTarget.value as T)}>
      {options.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
    </select>
  )
}

export function Check({ checked, onChange, children }: { checked: boolean; onChange: (v: boolean) => void; children: ComponentChildren }) {
  return <label class="check"><input type="checkbox" checked={checked} onChange={(e) => onChange(e.currentTarget.checked)} />{children}</label>
}

// ---------------------------------------------------------------- QR

export function Qr({ text, label }: { text: string; label: string }) {
  const q = qrcode(0, 'M')
  q.addData(text)
  q.make()
  const svg = q.createSvgTag({ cellSize: 4, margin: 2, scalable: true })
  return <div class="qr" role="img" aria-label={label} dangerouslySetInnerHTML={{ __html: svg }} />
}

// ---------------------------------------------------------------- building blocks of the redesign

/** A button with an optional icon and a real busy state (it cannot be pressed twice while busy). */
export function Button({ kind = 'primary', icon, busy, small, big, block, iconOnly, label, class: c, children, ...rest }: {
  kind?: 'primary' | 'ghost' | 'quiet' | 'danger' | 'danger-ghost' | 'ok'; icon?: IconName; busy?: boolean; small?: boolean; big?: boolean; block?: boolean
  iconOnly?: boolean; /** accessible name when the button shows only an icon */ label?: string; class?: string; children?: ComponentChildren
  disabled?: boolean; onClick?: (e: MouseEvent) => void; type?: 'button' | 'submit'; autoFocus?: boolean; title?: string; 'data-testid'?: string
}) {
  const cls = ['btn', kind === 'danger-ghost' ? 'danger ghost' : kind === 'primary' ? '' : kind, small && 'small', big && 'big', block && 'block', iconOnly && 'icon-only', busy && 'busy', c].filter(Boolean).join(' ')
  return <button {...(rest as Record<string, unknown>)} class={cls} disabled={rest.disabled || busy} aria-label={iconOnly ? label : undefined} aria-busy={busy || undefined}>{icon && <Icon name={icon} size={small ? 15 : 17} />}{children}</button>
}

/** A message with an icon: info, warning, ok or error. */
export function Banner({ kind = 'info', children }: { kind?: 'info' | 'warn' | 'ok' | 'err'; children: ComponentChildren }) {
  const icon: IconName = kind === 'warn' ? 'warning' : kind === 'ok' ? 'done' : kind === 'err' ? 'alert' : 'info'
  return <div class={'banner ' + kind} role={kind === 'err' ? 'alert' : 'note'}><Icon name={icon} /><div class="body">{children}</div></div>
}

/** Placeholder shapes while a page loads (a row of tiles and two blocks). */
export function Skeletons() {
  return (
    <div class="stack" aria-busy="true" aria-label="Loading">
      <div class="tiles"><div class="skel tile-skel" /><div class="skel tile-skel" /><div class="skel tile-skel" /><div class="skel tile-skel" /></div>
      <div class="skel block" />
      <div><div class="skel line" /><div class="skel line mid" /><div class="skel line short" /></div>
    </div>
  )
}

/** A number with a label and, optionally, a change against before (up is good unless [badUp]). */
export function StatTile({ label, value, icon, change, badUp }: { label: string; value: ComponentChildren; icon?: IconName; change?: { text: string; dir: 'up' | 'down' | 'flat' }; badUp?: boolean }) {
  const dir = change ? (badUp && change.dir !== 'flat' ? (change.dir === 'up' ? 'down' : 'up') : change.dir) : 'flat'
  return (
    <div class="tile">
      <div class="k">{icon && <Icon name={icon} size={14} />}{label}</div>
      <div class="v">{value}</div>
      {change && <div class={'d ' + dir}><Icon name={change.dir === 'down' ? 'trenddown' : 'trendup'} size={14} />{change.text}</div>}
    </div>
  )
}

/** An on/off setting. */
export function Switch({ checked, onChange, children, disabled }: { checked: boolean; onChange: (v: boolean) => void; children?: ComponentChildren; disabled?: boolean }) {
  return (
    <label class="switch">
      <input type="checkbox" role="switch" checked={checked} disabled={disabled} onChange={(e) => onChange(e.currentTarget.checked)} />
      <span class="track" />{children}
    </label>
  )
}

/** A small set of options, one chosen (dates, views). */
export function Segmented<K extends string>({ options, value, onChange, label }: { options: [K, string][]; value: K; onChange: (k: K) => void; label?: string }) {
  return <div class="seg" role="group" aria-label={label}>{options.map(([k, l]) => <button key={k} type="button" class={k === value ? 'on' : ''} aria-pressed={k === value} onClick={() => onChange(k)}>{l}</button>)}</div>
}

/** A panel that slides in from the right for longer edit forms. */
export function Drawer(props: { title: string; onClose: () => void; children: ComponentChildren; foot?: ComponentChildren; wide?: boolean }) {
  useEffect(() => {
    const k = (e: KeyboardEvent) => { if (e.key === 'Escape') props.onClose() }
    window.addEventListener('keydown', k)
    return () => window.removeEventListener('keydown', k)
  }, [props.onClose])
  return (
    <div class="backdrop drawer-wrap" onMouseDown={(e) => { if (e.target === e.currentTarget) props.onClose() }}>
      <div class={'drawer' + (props.wide ? ' wide' : '')} role="dialog" aria-modal="true" aria-label={props.title}>
        <div class="modal-head"><h2>{props.title}</h2><button class="x" onClick={props.onClose} aria-label="Close"><Icon name="close" /></button></div>
        <div class="modal-body" style={{ flex: 1 }}>{props.children}</div>
        {props.foot && <div class="modal-foot">{props.foot}</div>}
      </div>
    </div>
  )
}

/** Closes [onClose] on a click outside [ref] or on Escape. */
export function useDismiss(open: boolean, ref: { current: HTMLElement | null }, onClose: () => void) {
  useEffect(() => {
    if (!open) return
    const down = (e: MouseEvent) => { if (ref.current && !ref.current.contains(e.target as Node)) onClose() }
    const key = (e: KeyboardEvent) => { if (e.key === 'Escape') onClose() }
    document.addEventListener('mousedown', down); window.addEventListener('keydown', key)
    return () => { document.removeEventListener('mousedown', down); window.removeEventListener('keydown', key) }
  }, [open, ref, onClose])
}

/** Initials in a circle. */
export function Avatar({ name }: { name: string }) {
  const parts = name.trim().split(/\s+/).filter(Boolean)
  const text = ((parts[0]?.[0] ?? '?') + (parts.length > 1 ? parts[parts.length - 1]![0]! : '')).toUpperCase()
  return <span class="avatar" aria-hidden="true">{text}</span>
}
