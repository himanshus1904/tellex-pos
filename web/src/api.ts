// HTTP client for the Tellex API. Cookies carry the session (HttpOnly; scripts never see a token); every call sends
// X-Tellex: 1, which the server requires for cookie calls that change something (CSRF guard).

const BASE = ((import.meta.env.VITE_API_URL as string | undefined) ?? '').replace(/\/+$/, '')

export const apiBase = BASE

/**
 * Where the live connection goes when it is not where the API calls go: a website without its own domain reaches the
 * API through its own address (so the sign-in cookie works), but live updates go straight to the API, with a one-use
 * pass (see live.ts). Empty when the website and API share a domain.
 */
export const liveBase = ((import.meta.env.VITE_LIVE_URL as string | undefined) ?? '').replace(/\/+$/, '')

/** WebSocket address of the API (same host as the API, ws/wss to match). */
export function wsUrl(path: string): string {
  const base = liveBase || BASE || window.location.origin
  return base.replace(/^http/, 'ws') + path
}

export class ApiError extends Error {
  constructor(public status: number, public code: string, message: string, public hi = '', public perm = '') {
    super(message)
  }
  get offline() { return this.status === 0 }
}

/** Fired when the server says the website session ended, so the app can go back to sign-in. */
export const SIGNED_OUT = 'tellex:signed-out'
/** Fired when a device's staff PIN session ended (idle lock or sign-out elsewhere). */
export const STAFF_OUT = 'tellex:staff-out'
/** Fired when this browser is no longer a registered device (removed in the website). */
export const DEVICE_OUT = 'tellex:device-out'

type Opts = { portal?: boolean; web?: boolean; signal?: AbortSignal; quietAuth?: boolean }

async function request<T>(method: string, path: string, body?: unknown, opts: Opts = {}): Promise<T> {
  const headers: Record<string, string> = { 'X-Tellex': '1', Accept: 'application/json' }
  const raw = body instanceof Blob
  if (body !== undefined) headers['Content-Type'] = raw ? 'application/octet-stream' : 'application/json'
  if (opts.portal) headers['X-Tellex-Portal'] = '1'
  if (opts.web) headers['X-Tellex-Web'] = '1'
  let res: Response
  try {
    res = await fetch(BASE + path, {
      method, headers, credentials: 'include', signal: opts.signal, cache: 'no-store',
      body: body === undefined ? undefined : raw ? body : JSON.stringify(body),
    })
  } catch (e) {
    if ((e as Error).name === 'AbortError') throw e
    throw new ApiError(0, 'OFFLINE', 'No internet connection. Check the connection and try again.', 'इंटरनेट नहीं है। कनेक्शन देखकर फिर से करें।')
  }
  const text = await res.text()
  let data: unknown = null
  let notJson = false
  if (text) {
    try { data = JSON.parse(text) } catch { data = null; notJson = true }
  }
  // A successful answer that is not data means the call never reached the Tellex server (for example a website host
  // answering every address with its own page). Say so, rather than letting the screen fail on a missing field.
  if (res.ok && notJson) {
    throw new ApiError(502, 'NO_SERVER', 'The website cannot reach the Tellex server. Please try again in a minute, or tell the Tellex team.',
      'वेबसाइट Tellex सर्वर तक नहीं पहुँच पा रही। कृपया एक मिनट बाद फिर से करें।')
  }
  if (!res.ok) {
    const b = (data ?? {}) as { error?: string; code?: string; hi?: string; perm?: string }
    const err = new ApiError(res.status, b.code ?? 'HTTP_' + res.status, b.error ?? 'Something went wrong. Please try again.', b.hi ?? '', b.perm ?? '')
    if (res.status === 401 && !opts.quietAuth) {
      const deviceCall = /^\/v1\/(device|pos|kitchen|print)\//.test(path)
      if (err.code === 'STAFF_LOGIN') window.dispatchEvent(new CustomEvent(STAFF_OUT))
      else if (deviceCall && (err.code === 'UNAUTHORIZED' || err.code === 'DEVICE_REVOKED')) window.dispatchEvent(new CustomEvent(DEVICE_OUT))
      else if (!deviceCall && err.code === 'UNAUTHORIZED') window.dispatchEvent(new CustomEvent(SIGNED_OUT))
    }
    throw err
  }
  return data as T
}

export const api = {
  get: <T>(path: string, opts?: Opts) => request<T>('GET', path, undefined, opts),
  post: <T = { ok: boolean }>(path: string, body: unknown = {}, opts?: Opts) => request<T>('POST', path, body, opts),
  put: <T = { ok: boolean }>(path: string, body: unknown, opts?: Opts) => request<T>('PUT', path, body, opts),
  del: <T = { ok: boolean }>(path: string, opts?: Opts) => request<T>('DELETE', path, undefined, opts),
  /** The file itself is the request body (e.g. a payout sheet). */
  upload: <T>(path: string, file: Blob, opts?: Opts) => request<T>('POST', path, file, opts),
}

/** Fetches a file with the session cookie and saves it (works across the website and API addresses). */
export async function download(path: string, name: string): Promise<void> {
  const res = await fetch(BASE + path, { credentials: 'include', headers: { 'X-Tellex': '1' } }).catch(() => null)
  if (!res) throw new ApiError(0, 'OFFLINE', 'No internet connection. Check the connection and try again.')
  if (!res.ok) {
    const b = await res.json().catch(() => ({})) as { error?: string; code?: string }
    throw new ApiError(res.status, b.code ?? 'HTTP_' + res.status, b.error ?? 'Could not download. Please try again.')
  }
  const url = URL.createObjectURL(await res.blob())
  const a = document.createElement('a')
  a.href = url; a.download = name
  document.body.appendChild(a); a.click(); a.remove()
  setTimeout(() => URL.revokeObjectURL(url), 10_000)
}

/** Query string from defined values only. */
export function qs(params: Record<string, string | number | boolean | null | undefined>): string {
  const p = new URLSearchParams()
  for (const [k, v] of Object.entries(params)) if (v !== undefined && v !== null && v !== '') p.set(k, String(v))
  const s = p.toString()
  return s ? '?' + s : ''
}

/** A new idempotency key for actions that must never happen twice (KOT, payment). Kept by the caller across retries. */
export function requestId(): string {
  return 'w-' + crypto.randomUUID()
}

/**
 * POSTs [body] and reads the text/event-stream answer, calling [onEvent] for each event (pings skipped). Errors before
 * the stream opens are thrown as [ApiError]; an abort (Stop) rejects with an AbortError.
 */
export async function streamPost(path: string, body: unknown, onEvent: (event: string, data: Record<string, unknown>) => void, signal?: AbortSignal): Promise<void> {
  let res: Response
  try {
    res = await fetch(BASE + path, {
      method: 'POST', credentials: 'include', signal, cache: 'no-store',
      headers: { 'X-Tellex': '1', 'Content-Type': 'application/json', Accept: 'text/event-stream' },
      body: JSON.stringify(body),
    })
  } catch (e) {
    if ((e as Error).name === 'AbortError') throw e
    throw new ApiError(0, 'OFFLINE', 'No internet connection. Check the connection and try again.', 'इंटरनेट नहीं है। कनेक्शन देखकर फिर से करें।')
  }
  if (!res.ok || !res.body) {
    const b = await res.json().catch(() => ({})) as { error?: string; code?: string; hi?: string }
    if (res.status === 401 && b.code === 'UNAUTHORIZED') window.dispatchEvent(new CustomEvent(SIGNED_OUT))
    throw new ApiError(res.status, b.code ?? 'HTTP_' + res.status, b.error ?? 'The assistant is not available right now.', b.hi ?? '')
  }
  const reader = res.body.getReader()
  const dec = new TextDecoder()
  let buf = ''
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    buf += dec.decode(value, { stream: true })
    let i: number
    while ((i = buf.indexOf('\n\n')) >= 0) {
      const chunk = buf.slice(0, i); buf = buf.slice(i + 2)
      let ev = 'message', data = ''
      for (const line of chunk.split('\n')) {
        if (line.startsWith('event:')) ev = line.slice(6).trim()
        else if (line.startsWith('data:')) data += line.slice(5).trim()
      }
      if (ev === 'ping' || !data) continue
      let parsed: Record<string, unknown>
      try { parsed = JSON.parse(data) as Record<string, unknown> } catch { continue }   // a broken frame is skipped
      onEvent(ev, parsed)
    }
  }
}
