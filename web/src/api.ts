// HTTP client for the Tellex API. Cookies carry the session (HttpOnly; scripts never see a token); every call sends
// X-Tellex: 1, which the server requires for cookie calls that change something (CSRF guard).

const BASE = ((import.meta.env.VITE_API_URL as string | undefined) ?? '').replace(/\/+$/, '')

export const apiBase = BASE

/** WebSocket address of the API (same host as the API, ws/wss to match). */
export function wsUrl(path: string): string {
  const base = BASE || window.location.origin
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
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  if (opts.portal) headers['X-Tellex-Portal'] = '1'
  if (opts.web) headers['X-Tellex-Web'] = '1'
  let res: Response
  try {
    res = await fetch(BASE + path, {
      method, headers, credentials: 'include', signal: opts.signal, cache: 'no-store',
      body: body === undefined ? undefined : JSON.stringify(body),
    })
  } catch (e) {
    if ((e as Error).name === 'AbortError') throw e
    throw new ApiError(0, 'OFFLINE', 'No internet connection. Check the connection and try again.', 'इंटरनेट नहीं है। कनेक्शन देखकर फिर से करें।')
  }
  const text = await res.text()
  let data: unknown = null
  if (text) {
    try { data = JSON.parse(text) } catch { data = null }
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
