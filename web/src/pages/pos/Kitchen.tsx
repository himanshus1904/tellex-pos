// Kitchen screen: KOTs as tickets, oldest first. Tap to start, mark ready, mark served. A new KOT beeps.
// Timers use the server clock, so a wrong tablet clock does not show wrong waiting times.

import { useEffect, useRef, useState } from 'preact/hooks'
import { api } from '../../api'
import { since } from '../../format'
import { useLive } from '../../live'
import type { KitchenQueue, KitchenTicket } from '../../types'
import { act, useLoad } from '../../ui/kit'
import { Copyright } from '../../ui/chrome'
import { Icon } from '../../ui/icons'
import { DeviceGate, useDevice } from './device'

const LATE_MIN = 15
const typeLabel = (t: string) => ({ DINE_IN: 'Dine-in', TAKEAWAY: 'Takeaway', DELIVERY: 'Delivery', SWIGGY: 'Swiggy', ZOMATO: 'Zomato', EXPRESS: 'Express' } as Record<string, string>)[t] ?? t

export function KitchenApp() {
  return <DeviceGate kinds={['KITCHEN']} needsStaff={false}><Kitchen /></DeviceGate>
}

function Kitchen() {
  const d = useDevice()
  const [section, setSection] = useState<string>(() => localStorage.getItem('dx.kitchen') ?? localStorage.getItem('tlx.kitchen') ?? '')
  const load = useLoad(() => api.get<KitchenQueue>('/v1/kitchen/queue' + (section ? '?kitchen=' + section : '')), [section])
  const up = useLive('/v1/live', ['kitchen'], load.reload)
  const [now, setNow] = useState(Date.now())
  const skew = useRef(0)
  const seen = useRef<Set<string> | null>(null)
  const [sections, setSections] = useState<[string, string][]>([])
  // a person may switch the new-ticket sound off on a screen that sits in a noisy kitchen; it is kept on this screen
  const [muted, setMuted] = useState(() => localStorage.getItem('dx.kitchen.mute') === '1')
  const mutedRef = useRef(muted)
  mutedRef.current = muted

  useEffect(() => { const t = window.setInterval(() => setNow(Date.now()), 15_000); return () => window.clearInterval(t) }, [])
  // a safety net: reload every minute even if a live ping was missed
  useEffect(() => { const t = window.setInterval(load.reload, 60_000); return () => window.clearInterval(t) }, [load.reload])

  const q = load.data
  useEffect(() => {
    if (!q) return
    skew.current = q.serverTime - Date.now()
    if (!section) {
      const m = new Map<string, string>()
      q.tickets.forEach((t) => { if (t.kitchenId) m.set(t.kitchenId, t.kitchen) })
      setSections((old) => { const all = new Map([...old, ...m]); return [...all.entries()] })
    }
    const ids = new Set(q.tickets.map((t) => t.id))
    if (seen.current && q.tickets.some((t) => !seen.current!.has(t.id)) && !mutedRef.current) beep()
    seen.current = ids
  }, [q, section])

  const pick = (k: string) => { setSection(k); localStorage.setItem('dx.kitchen', k); seen.current = null }
  const set = (t: KitchenTicket, status: string) => act(() => api.post(`/v1/kitchen/kots/${t.id}/status`, { status })).then(load.reload)
  const nowS = now + skew.current

  return (
    <div class="kds">
      <div class="pos-bar">
        <h1>Kitchen · {d.hello.outletName}</h1>
        <div class="pill-row">
          <button class={'pill' + (section === '' ? ' on' : '')} onClick={() => pick('')}>All</button>
          {sections.map(([id, name]) => <button key={id} class={'pill' + (section === id ? ' on' : '')} onClick={() => pick(id)}>{name}</button>)}
        </div>
        <span class="grow" />
        <button class="btn ghost small" aria-pressed={!muted} title={muted ? 'Sound is off' : 'Sound is on'}
          onClick={() => { const m = !muted; setMuted(m); localStorage.setItem('dx.kitchen.mute', m ? '1' : '0'); if (!m) beep() }}>
          <Icon name={muted ? 'mute' : 'volume'} size={16} />{muted ? 'Sound off' : 'Sound on'}</button>
        <span class={'live-dot' + (up ? '' : ' off')} title={up ? 'Live' : 'Reconnecting'} />
        <span class="small">{q ? q.tickets.length + ' open' : ''}</span>
      </div>
      {load.error && !q ? <div class="err" style={{ margin: 12 }}>Cannot load orders. Retrying…</div> : null}
      <div class="tickets">
        {q && q.tickets.length === 0 && <p class="muted" style={{ padding: 20 }}>No open KOTs.</p>}
        {q?.tickets.map((t) => {
          const mins = (nowS - t.createdAt) / 60_000
          const cls = t.kitchenStatus === 'READY' ? 'ready' : mins > LATE_MIN ? 'late' : t.kitchenStatus === 'PREPARING' ? 'cooking' : ''
          return (
            <div key={t.id} class={'ticket ' + cls}>
              <div class="ticket-head">
                <span>KOT {t.no}</span>
                <span class="grow">{t.table ? 'Table ' + t.table : typeLabel(t.type) + ' #' + t.orderNo}{t.platformRef ? ' · ' + t.platformRef : ''}</span>
                <span class="num">{since(t.createdAt, nowS)}</span>
              </div>
              <div class="small muted" style={{ padding: '4px 12px 0' }}>{t.kitchen}{t.isNc ? ' · NC' : ''}</div>
              <ul>
                {t.items.map((i, n) => (
                  <li key={n} class={i.cancelled ? 'gone' : ''}>
                    <b>{i.qty} ×</b> {i.name}{i.variant ? ' (' + i.variant + ')' : ''}
                    {i.nameHi && <span class="hi muted"> · {i.nameHi}</span>}
                    {i.addons.length > 0 && <div class="small">+ {i.addons.join(', ')}</div>}
                    {i.note && <div class="note-line">{i.note}</div>}
                  </li>
                ))}
              </ul>
              <div class="ticket-foot">
                {t.kitchenStatus === 'NEW' && <button class="btn block" onClick={() => void set(t, 'PREPARING')}>Start</button>}
                {t.kitchenStatus === 'PREPARING' && <button class="btn ok block" onClick={() => void set(t, 'READY')}>Ready</button>}
                {t.kitchenStatus === 'READY' && <>
                  <button class="btn ghost" onClick={() => void set(t, 'PREPARING')}>Undo</button>
                  <button class="btn block" onClick={() => void set(t, 'SERVED')}>Served</button>
                </>}
              </div>
            </div>
          )
        })}
      </div>
      <Copyright class="pos-foot" />
    </div>
  )
}

let audio: AudioContext | null = null
function beep() {
  try {
    audio ??= new AudioContext()
    const o = audio.createOscillator(), g = audio.createGain()
    o.frequency.value = 880; g.gain.value = 0.2
    o.connect(g); g.connect(audio.destination)
    o.start(); o.stop(audio.currentTime + 0.35)
  } catch { /* sound is optional (browsers need one tap on the page first) */ }
}
