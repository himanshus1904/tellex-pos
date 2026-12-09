// Zomato / Swiggy orders as a counter sees them: new orders ring until someone answers, accept (with preparation
// time), reject (with a reason), mark ready; plus pausing the store per platform. Used by the browser counter and the
// website's Integrations page, which call the same server rules through different paths.

import { useEffect, useRef, useState } from 'preact/hooks'
import { api, requestId } from '../api'
import { money, since, time } from '../format'
import type { AggOrder, OnlineBoard } from '../types'
import { act, ErrorBox, Field, Input, Modal, useAction } from './kit'

export const PLATFORM: Record<string, string> = { ZOMATO: 'Zomato', SWIGGY: 'Swiggy', OTHER: 'Online' }
export const STATE: Record<string, [string, string]> = {
  NEW: ['New', 'bad'], ACCEPTED: ['Preparing', 'run'], READY: ['Ready', 'ok'], DISPATCHED: ['Picked up', 'ok'], COMPLETED: ['Delivered', 'grey'],
  REJECTED: ['Rejected', 'grey'], CANCELLED: ['Cancelled', 'grey'], TIMED_OUT: ['Timed out', 'grey'],
}
const REASONS = ['Items out of stock', 'Kitchen is too busy', 'Restaurant is closing', 'Other']
const PREP = [10, 15, 20, 25, 30, 40, 45, 60]

/**
 * A repeating two-tone ring while [on]. Browsers allow sound only after the page has been tapped once, so [blocked]
 * says when the user must tap "Turn on sound".
 */
export function useRing(on: boolean) {
  const ctx = useRef<AudioContext | null>(null)
  const [muted, setMuted] = useState(false)
  const [blocked, setBlocked] = useState(false)
  const unlock = () => {
    try {
      ctx.current ??= new AudioContext()
      void ctx.current.resume().then(() => setBlocked(ctx.current?.state !== 'running'))
    } catch { setBlocked(true) }
  }
  useEffect(() => {
    if (!on || muted) return
    const beep = () => {
      try {
        ctx.current ??= new AudioContext()
        const a = ctx.current
        if (a.state !== 'running') { setBlocked(true); void a.resume(); return }
        setBlocked(false)
        ;[0, 0.28].forEach((at, i) => {
          const o = a.createOscillator(), g = a.createGain()
          o.frequency.value = i === 0 ? 880 : 660
          g.gain.setValueAtTime(0.0001, a.currentTime + at)
          g.gain.exponentialRampToValueAtTime(0.35, a.currentTime + at + 0.02)
          g.gain.exponentialRampToValueAtTime(0.0001, a.currentTime + at + 0.25)
          o.connect(g).connect(a.destination)
          o.start(a.currentTime + at); o.stop(a.currentTime + at + 0.26)
        })
      } catch { setBlocked(true) }
    }
    beep()
    const t = window.setInterval(beep, 2500)
    return () => window.clearInterval(t)
  }, [on, muted])
  return { muted, setMuted, blocked: on && !muted && blocked, unlock }
}

type Paths = { act: (id: number) => string; store: string }

/** The live list: new first. [canAct]: may accept / mark ready; [onOpen]: show an order's timeline (website). */
export function OnlineList({ board, paths, canAct, reload, now, onOpen, withApproval }: {
  board: OnlineBoard; paths: Paths; canAct: boolean; reload: () => void; now: number; onOpen?: (o: AggOrder) => void
  withApproval?: <T>(fn: (approval: string | null) => Promise<T>) => Promise<T | undefined>
}) {
  const [reject, setReject] = useState<AggOrder | null>(null)
  const open = board.orders.filter((o) => ['NEW', 'ACCEPTED', 'READY', 'DISPATCHED'].includes(o.state) || o.issue)
  const done = board.orders.filter((o) => !open.includes(o))
  const send = (o: AggOrder, action: string, extra: Record<string, unknown> = {}) =>
    act(() => api.post(paths.act(o.id), { action, requestId: requestId(), ...extra }),
      action === 'ACCEPT' ? `Accepted ${PLATFORM[o.platform] ?? ''} ${o.externalId}. KOT sent to the kitchen.` : action === 'READY' ? 'Marked ready and billed.' : undefined).then(reload)
  return (
    <div class="stack">
      {open.length === 0 && <p class="muted">No online orders waiting.</p>}
      <div class="online-grid">
        {open.map((o) => <OrderCard key={o.id} o={o} now={now} canAct={canAct} defaultPrep={board.prepMinutes}
          onAccept={(prep) => void send(o, 'ACCEPT', { prepMinutes: prep })} onReady={() => void send(o, 'READY')} onReject={() => setReject(o)} onOpen={onOpen} />)}
      </div>
      {done.length > 0 && <details>
        <summary class="small muted">Finished in the last few hours ({done.length})</summary>
        <div class="online-grid" style={{ marginTop: 8 }}>
          {done.map((o) => <OrderCard key={o.id} o={o} now={now} canAct={false} defaultPrep={board.prepMinutes} onOpen={onOpen} />)}
        </div>
      </details>}
      {reject && <RejectModal o={reject} onClose={() => setReject(null)} send={async (reason) => {
        const go = (approval: string | null) => api.post(paths.act(reject.id), { action: 'REJECT', reason, requestId: requestId(), approval })
        const r = withApproval ? await withApproval(go) : await go(null)
        if (r !== undefined) { setReject(null); reload() }
      }} />}
    </div>
  )
}

function OrderCard({ o, now, canAct, defaultPrep, onAccept, onReady, onReject, onOpen }: {
  o: AggOrder; now: number; canAct: boolean; defaultPrep: number
  onAccept?: (prep: number) => void; onReady?: () => void; onReject?: () => void; onOpen?: (o: AggOrder) => void
}) {
  const [prep, setPrep] = useState(PREP.includes(defaultPrep) ? defaultPrep : 20)
  const [label, cls] = STATE[o.state] ?? [o.state, 'grey']
  const left = o.acceptBy ? Math.max(0, Math.round((o.acceptBy - now) / 1000)) : null
  return (
    <div class={'card online-card' + (o.state === 'NEW' ? ' new' : '')}>
      <div class="row" style={{ gap: 8 }}>
        <b>{PLATFORM[o.platform] ?? o.platform}</b>
        <span class="small muted">#{o.externalId}</span>
        <span class="grow" />
        <span class={'badge ' + cls}>{label}</span>
      </div>
      <div class="small muted">{time(o.receivedAt)} · {since(o.receivedAt, now)} ago{o.paymentMode === 'COD' ? ' · Cash on delivery' : ''}{o.actedBy ? ' · ' + o.actedBy : ''}</div>
      <ul class="online-items">
        {o.items.map((i, n) => (
          <li key={n}><b>{i.qty} ×</b> {i.name}{i.options.length > 0 && <span class="small muted"> ({i.options.map((x) => x.name).join(', ')})</span>}
            {i.note && <div class="small">“{i.note}”</div>}</li>
        ))}
      </ul>
      {o.note && <div class="small"><b>Note:</b> {o.note}</div>}
      <div class="row small"><span class="grow muted">{o.customerName}{o.riderName ? ` · Rider ${o.riderName}${o.riderStatus ? ' (' + o.riderStatus.replace(/_/g, ' ') + ')' : ''}` : ''}</span><b class="num">{money(o.total)}</b></div>
      {(o.orderNo > 0 || o.billLabel) && <div class="small muted">{o.orderNo > 0 ? `Order #${o.orderNo}` : ''}{o.billLabel ? ` · Bill ${o.billLabel}` : ''}</div>}
      {o.cancelReason && ['CANCELLED', 'REJECTED'].includes(o.state) && <div class="small muted">Reason: {o.cancelReason}</div>}
      {o.issue && <div class="warn small">{o.issue}</div>}
      {canAct && o.state === 'NEW' && (
        <div class="row" style={{ gap: 6 }}>
          {left !== null && <span class={'small ' + (left < 60 ? 'bad-text' : 'muted')}>{Math.floor(left / 60)}:{String(left % 60).padStart(2, '0')} left</span>}
          <span class="grow" />
          <select class="select" style={{ width: 'auto' }} aria-label="Preparation time" value={prep} onChange={(e) => setPrep(Number(e.currentTarget.value))}>
            {PREP.map((m) => <option key={m} value={m}>{m} min</option>)}
          </select>
          <button class="btn ghost small" onClick={onReject}>Reject</button>
          <button class="btn small" onClick={() => onAccept?.(prep)}>Accept</button>
        </div>
      )}
      {canAct && o.state === 'ACCEPTED' && <div class="row"><span class="grow" /><button class="btn small" onClick={onReady}>Food ready</button></div>}
      {onOpen && <button class="link small" style={{ alignSelf: 'flex-start' }} onClick={() => onOpen(o)}>Timeline & details</button>}
    </div>
  )
}

function RejectModal({ o, onClose, send }: { o: AggOrder; onClose: () => void; send: (reason: string) => Promise<void> }) {
  const [why, setWhy] = useState(REASONS[0]!)
  const [other, setOther] = useState('')
  const a = useAction()
  const reason = why === 'Other' ? other.trim() : why
  return (
    <Modal title={`Reject ${PLATFORM[o.platform] ?? ''} order ${o.externalId}?`} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Back</button>
      <button class="btn danger" disabled={a.busy || !reason} onClick={() => void a.run(() => send(reason))}>Reject order</button>
    </>}>
      <p class="small muted">The platform tells the customer. Rejecting often can lower the restaurant's ranking on the platform.</p>
      <div class="pill-row">{REASONS.map((r) => <button key={r} class={'pill' + (why === r ? ' on' : '')} onClick={() => setWhy(r)}>{r}</button>)}</div>
      {why === 'Other' && <Field label="Reason"><Input value={other} onValue={setOther} maxLength={120} autoFocus /></Field>}
      <ErrorBox error={a.error} />
    </Modal>
  )
}

/** Zomato / Swiggy taking orders or paused, with a switch for each. */
export function StoreSwitches({ board, paths, canPause, reload, withApproval }: {
  board: OnlineBoard; paths: Paths; canPause: boolean; reload: () => void
  withApproval?: <T>(fn: (approval: string | null) => Promise<T>) => Promise<T | undefined>
}) {
  const set = (platform: string, open: boolean) => act(async () => {
    const go = (approval: string | null) => api.post(paths.store, { platform, open, approval })
    return withApproval ? withApproval(go) : go(null)
  }, open ? `${PLATFORM[platform]} is taking orders again.` : `${PLATFORM[platform]} is paused.`).then(reload)
  return (
    <div class="row" style={{ gap: 8, flexWrap: 'wrap' }}>
      {['ZOMATO', 'SWIGGY'].map((p) => {
        const open = board.storeOpen[p] !== false
        return (
          <span key={p} class="row" style={{ gap: 6 }}>
            <span class={'badge ' + (open ? 'ok' : 'bad')}>{PLATFORM[p]} {open ? 'open' : 'paused'}</span>
            {canPause && <button class="btn ghost small" onClick={() => void set(p, !open)}>{open ? 'Pause' : 'Resume'}</button>}
          </span>
        )
      })}
    </div>
  )
}
