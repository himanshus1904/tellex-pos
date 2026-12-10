// Live pings from /v1/live. The server sends only "what changed" topics (floor, kitchen, bills, menu, day, print,
// customers, expenses, stock); screens reload their own data. After any reconnect every listener reloads, because
// pings sent while disconnected are lost.

import { useEffect, useRef, useState } from 'preact/hooks'
import { api, liveBase, wsUrl } from './api'

type Listener = { topics: Set<string> | null; fn: () => void }

class LiveSocket {
  private ws: WebSocket | null = null
  private listeners = new Set<Listener>()
  private statusListeners = new Set<(up: boolean) => void>()
  private backoff = 1000
  private timer: number | undefined
  private pinger: number | undefined
  private stopped = true
  up = false
  /** Server clock minus this clock, from the hello message (kitchen timers use server time). */
  skew = 0

  constructor(private path: string) {}

  start() {
    if (!this.stopped) return
    this.stopped = false
    void this.connect()
    document.addEventListener('visibilitychange', this.onVisible)
    window.addEventListener('online', this.onVisible)
  }

  stop() {
    this.stopped = true
    window.clearTimeout(this.timer)
    window.clearInterval(this.pinger)
    document.removeEventListener('visibilitychange', this.onVisible)
    window.removeEventListener('online', this.onVisible)
    this.ws?.close()
    this.ws = null
    this.setUp(false)
  }

  private onVisible = () => {
    // phones and laptops freeze background tabs; reconnect at once when the page is back
    if (document.visibilityState === 'visible' && !this.up && !this.stopped) {
      window.clearTimeout(this.timer)
      this.backoff = 1000
      void this.connect()
    }
  }

  private setUp(up: boolean) {
    if (this.up === up) return
    this.up = up
    this.statusListeners.forEach((f) => f(up))
  }

  private attempt = 0

  /** The address to open: with a one-use pass when the live connection goes to another address than the API calls. */
  private async address(): Promise<string> {
    if (!liveBase) return wsUrl(this.path)
    const [path, query = ''] = this.path.split('?')
    const r = await api.post<{ ticket: string }>(`${path}/ticket${query ? '?' + query : ''}`, {}, { quietAuth: true })
    return wsUrl(`${path}?ticket=${encodeURIComponent(r.ticket)}`)
  }

  private async connect() {
    if (this.stopped) return
    this.ws?.close()
    this.ws = null
    const mine = ++this.attempt
    let url: string
    try { url = await this.address() } catch { if (mine === this.attempt) this.retry(); return }
    // stopped, or a newer attempt started, while the pass was on its way
    if (this.stopped || mine !== this.attempt) return
    let ws: WebSocket
    try { ws = new WebSocket(url) } catch { this.retry(); return }
    this.ws = ws
    ws.onmessage = (e) => {
      let m: { t?: string; now?: number; topics?: string[] }
      try { m = JSON.parse(String(e.data)) } catch { return }
      if (m.t === 'hello') {
        if (m.now) this.skew = m.now - Date.now()
        this.backoff = 1000
        const wasUp = this.up
        this.setUp(true)
        // (re)connected: anything may have changed meanwhile
        if (!wasUp) this.listeners.forEach((l) => l.fn())
      } else if (m.t === 'pong') {
        if (m.now) this.skew = m.now - Date.now()
      } else if (m.t === 'changed' && Array.isArray(m.topics)) {
        const topics = m.topics
        this.listeners.forEach((l) => { if (!l.topics || topics.some((t) => l.topics!.has(t))) l.fn() })
      }
    }
    ws.onclose = () => {
      if (this.ws !== ws) return
      this.ws = null
      window.clearInterval(this.pinger)
      this.setUp(false)
      this.retry()
    }
    ws.onerror = () => ws.close()
    window.clearInterval(this.pinger)
    this.pinger = window.setInterval(() => { if (ws.readyState === WebSocket.OPEN) ws.send('ping') }, 20_000)
  }

  private retry() {
    if (this.stopped) return
    window.clearTimeout(this.timer)
    const wait = this.backoff + Math.floor(Math.random() * 500)
    this.backoff = Math.min(this.backoff * 2, 30_000)
    this.timer = window.setTimeout(() => { void this.connect() }, wait)
  }

  on(topics: string[] | null, fn: () => void): () => void {
    const l: Listener = { topics: topics ? new Set(topics) : null, fn }
    this.listeners.add(l)
    return () => this.listeners.delete(l)
  }

  onStatus(fn: (up: boolean) => void): () => void {
    this.statusListeners.add(fn)
    return () => this.statusListeners.delete(fn)
  }
}

const sockets = new Map<string, LiveSocket>()

/** The shared socket for a path: "/v1/live" (device) or "/v1/live?outlet=<id>" (website). */
export function liveSocket(path: string): LiveSocket {
  let s = sockets.get(path)
  if (!s) { s = new LiveSocket(path); sockets.set(path, s) }
  s.start()
  return s
}

export function stopLive() {
  sockets.forEach((s) => s.stop())
  sockets.clear()
}

/**
 * Calls [reload] whenever one of [topics] changes at the outlet (and after reconnects). Several pings in a burst
 * cause one reload (250 ms debounce). Returns whether the live connection is up.
 */
export function useLive(path: string | null, topics: string[] | null, reload: () => void): boolean {
  const fn = useRef(reload)
  fn.current = reload
  const [up, setUp] = useState(false)
  const key = topics ? topics.join(',') : '*'
  useEffect(() => {
    if (!path) return
    const s = liveSocket(path)
    setUp(s.up)
    let t: number | undefined
    const off = s.on(topics, () => { window.clearTimeout(t); t = window.setTimeout(() => fn.current(), 250) })
    const offStatus = s.onStatus(setUp)
    return () => { off(); offStatus(); window.clearTimeout(t) }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [path, key])
  return up
}

/** Server time now (uses the offset learned from the live socket). */
export function serverNow(path: string): number {
  return Date.now() + (sockets.get(path)?.skew ?? 0)
}
