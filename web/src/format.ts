// Money is kept in paise (integers) everywhere; only these helpers turn it into text and back.

const inr = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR', minimumFractionDigits: 2, maximumFractionDigits: 2 })
const inr0 = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR', minimumFractionDigits: 0, maximumFractionDigits: 0 })

/** ₹1,23,456.50 */
export function money(paise: number | null | undefined): string {
  return inr.format((paise ?? 0) / 100)
}
/** ₹1,23,457 (for dashboards and tiles) */
export function money0(paise: number | null | undefined): string {
  return inr0.format(Math.round((paise ?? 0) / 100))
}
/** 1234.5 → "1234.50" (for editing in an input) */
export function rupees(paise: number | null | undefined): string {
  if (paise === null || paise === undefined) return ''
  const neg = paise < 0
  const a = Math.abs(Math.round(paise))
  return (neg ? '-' : '') + Math.floor(a / 100) + '.' + String(a % 100).padStart(2, '0')
}

/**
 * What the user typed ("1,250", "₹ 99.5", "12.05") → paise, exactly (no floating point). Null when it is not an amount.
 * At most 2 decimals; up to ₹1 crore by default.
 */
export function parseRupees(text: string, max = 1_00_00_000_00): number | null {
  const t = text.replace(/[₹,\s]/g, '')
  const m = /^(\d{1,9})(?:\.(\d{0,2}))?$/.exec(t)
  if (!m) return null
  const p = Number(m[1]) * 100 + Number((m[2] ?? '').padEnd(2, '0'))
  return p > max ? null : p
}

/** 500 → "5%", 250 → "2.5%" */
export function pct(bps: number | null | undefined): string {
  if (bps === null || bps === undefined) return ''
  return (bps / 100).toLocaleString('en-IN', { maximumFractionDigits: 2 }) + '%'
}
/** "2.5" → 250; null when not a percent in 0–100 */
export function parsePct(text: string): number | null {
  const t = text.replace(/[%\s]/g, '')
  const m = /^(\d{1,3})(?:\.(\d{0,2}))?$/.exec(t)
  if (!m) return null
  const b = Number(m[1]) * 100 + Number((m[2] ?? '').padEnd(2, '0'))
  return b > 10_000 ? null : b
}

export const GST_RATES = [0, 500, 1200, 1800, 2800]

const dtf = new Intl.DateTimeFormat('en-IN', { day: '2-digit', month: 'short', year: 'numeric' })
const tf = new Intl.DateTimeFormat('en-IN', { hour: '2-digit', minute: '2-digit', hour12: true })
export const date = (ms: number | null | undefined) => (ms ? dtf.format(ms) : '')
export const time = (ms: number | null | undefined) => (ms ? tf.format(ms) : '')
export const dateTime = (ms: number | null | undefined) => (ms ? dtf.format(ms) + ', ' + tf.format(ms) : '')

/** "5 min", "1 h 20 min" since [from] (server clock offset applied by the caller). */
export function since(from: number, now: number): string {
  const m = Math.max(0, Math.floor((now - from) / 60_000))
  if (m < 60) return m + ' min'
  return Math.floor(m / 60) + ' h ' + (m % 60) + ' min'
}
/** "2 min ago" / "never" */
export function ago(ms: number | null | undefined, now = Date.now()): string {
  if (!ms) return 'never'
  const s = Math.max(0, Math.floor((now - ms) / 1000))
  if (s < 60) return 'just now'
  if (s < 3600) return Math.floor(s / 60) + ' min ago'
  if (s < 86_400) return Math.floor(s / 3600) + ' h ago'
  return date(ms)
}

/** yyyy-mm-dd of a local date, for <input type=date>. */
export function isoDay(d: Date): string {
  return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0')
}

/** Indian mobile number: 10 digits starting 6–9 (a leading +91 / 0 is removed). */
export function cleanPhone(text: string): string | null {
  let d = text.replace(/\D/g, '')
  if (d.length === 12 && d.startsWith('91')) d = d.slice(2)
  if (d.length === 11 && d.startsWith('0')) d = d.slice(1)
  return /^[6-9]\d{9}$/.test(d) ? d : null
}

/** "1 bill", "3 bills": count plus a simple English plural. */
export const count = (n: number, one: string, many = one + 's') => `${n} ${n === 1 ? one : many}`
