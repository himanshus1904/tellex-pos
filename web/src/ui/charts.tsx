// Small SVG/HTML charts for the dashboard. No chart library: a handful of marks, each with a hover/focus tooltip.
// Colour rules (palette validated for colour-blind readers, see --s1..--s6 in styles.css): a payment mode or channel
// keeps its colour whatever its rank; text is always in text colours, never the series colour; one axis only.

import type { ComponentChildren } from 'preact'
import { useEffect, useRef, useState } from 'preact/hooks'
import { count } from '../format'
import '../styles/charts.css'

export const MODE_COLORS: Record<string, string> = { CASH: 'var(--s1)', CARD: 'var(--s2)', UPI: 'var(--s3)', ONLINE: 'var(--s4)', CREDIT: 'var(--s5)', WALLET: 'var(--s6)' }
export const CHANNEL_COLORS: Record<string, string> = { DINE_IN: 'var(--s1)', TAKEAWAY: 'var(--s3)', DELIVERY: 'var(--s6)', EXPRESS: 'var(--s5)', SWIGGY: 'var(--s2)', ZOMATO: 'var(--s4)' }
const FALLBACK = ['var(--s1)', 'var(--s2)', 'var(--s3)', 'var(--s4)', 'var(--s5)', 'var(--s6)']
export const colorFor = (map: Record<string, string>, key: string, i: number) => map[key] ?? FALLBACK[i % FALLBACK.length]!

type Tip = { x: number; y: number; lines: string[] } | null

/** One floating tooltip per chart, placed near the pointer (or the focused mark) and kept on screen. */
function useTip() {
  const [tip, setTip] = useState<Tip>(null)
  const show = (lines: string[]) => ({
    onMouseMove: (e: MouseEvent) => setTip({ x: e.clientX, y: e.clientY, lines }),
    onMouseLeave: () => setTip(null),
    onFocus: (e: FocusEvent) => { const r = (e.currentTarget as Element).getBoundingClientRect(); setTip({ x: r.left + r.width / 2, y: r.top, lines }) },
    onBlur: () => setTip(null),
    onTouchStart: (e: TouchEvent) => { const t = e.touches[0]; if (t) setTip({ x: t.clientX, y: t.clientY, lines }) },
    tabIndex: 0,
  })
  const node = tip && (
    <div class="chart-tip" role="tooltip" style={{ left: Math.min(window.innerWidth - 220, Math.max(8, tip.x + 14)) + 'px', top: Math.max(8, tip.y - 56) + 'px' }}>
      {tip.lines.map((l, i) => (i === 0 ? <b key={i}>{l}</b> : <div key={i}>{l}</div>))}
    </div>
  )
  return { show, node }
}

function niceMax(v: number) {
  if (v <= 0) return 1
  const p = Math.pow(10, Math.floor(Math.log10(v)))
  const n = v / p
  return (n <= 1 ? 1 : n <= 2 ? 2 : n <= 2.5 ? 2.5 : n <= 5 ? 5 : 10) * p
}
const roundTop = (x: number, y: number, w: number, h: number, r: number) =>
  `M${x},${y + h}V${y + r}Q${x},${y} ${x + r},${y}H${x + w - r}Q${x + w},${y} ${x + w},${y + r}V${y + h}Z`

export interface ColumnPoint { label: string; value: number; strong?: boolean; tip: string[] }

/** Vertical columns on one axis (e.g. sales by hour); strong columns (peaks) in the brand colour. */
export function Columns({ points, fmt, title }: { points: ColumnPoint[]; fmt: (v: number) => string; title: string }) {
  const { show, node } = useTip()
  const box = useRef<HTMLDivElement>(null)
  const [boxW, setBoxW] = useState(0)
  useEffect(() => {
    const el = box.current
    if (!el) return
    const ro = new ResizeObserver(() => setBoxW(Math.floor(el.clientWidth)))
    ro.observe(el)
    setBoxW(Math.floor(el.clientWidth))
    return () => ro.disconnect()
  }, [])
  if (points.length === 0) return <p class="muted small">No sales in this period.</p>
  // Drawn at real pixel size (not stretched), so text stays 11px and bars stay thin on any screen; scrolls when narrow.
  const W = Math.max(boxW || 320, points.length * 30), H = 200, padL = 56, padT = 10, padB = 26
  const plotH = H - padT - padB, slot = (W - padL - 4) / points.length, bw = Math.min(28, slot * 0.6)
  const top = niceMax(Math.max(...points.map((p) => p.value)))
  const ticks = [0, 0.5, 1].map((f) => top * f)
  return (
    <div class="chart-cols" ref={box}>
      <svg width={W} height={H} viewBox={`0 0 ${W} ${H}`} role="img" aria-label={title}>
        <title>{title}</title>
        {ticks.map((t) => {
          const y = padT + plotH - (plotH * t) / top
          return <g key={t}><line x1={padL} x2={W - 4} y1={y} y2={y} class="chart-grid" /><text x={padL - 6} y={y + 4} text-anchor="end" class="chart-axis">{fmt(t)}</text></g>
        })}
        {points.map((p, i) => {
          const h = (plotH * p.value) / top, x = padL + slot * i + (slot - bw) / 2, y = padT + plotH - h
          return (
            <g key={p.label} {...show(p.tip)} class="chart-col" aria-label={p.tip.join(', ')}>
              <rect x={padL + slot * i} y={padT} width={slot} height={plotH} fill="transparent" />
              {h > 0 && <path d={roundTop(x, y, bw, h, Math.min(4, h))} fill={p.strong ? 'var(--brand)' : 'var(--brand-col)'} />}
              <text x={padL + slot * i + slot / 2} y={H - 8} text-anchor="middle" class={'chart-axis' + (p.strong ? ' strong' : '')}>{p.label}</text>
            </g>
          )
        })}
        <line x1={padL} x2={W - 4} y1={padT + plotH} y2={padT + plotH} class="chart-base" />
      </svg>
      {node}
    </div>
  )
}

/** Ranked horizontal bars (top items); the first row is emphasised. */
export function HBars({ rows, ranked }: { rows: { label: string; value: number; right: ComponentChildren }[]; ranked?: boolean }) {
  if (rows.length === 0) return <p class="muted small">Nothing yet.</p>
  const max = Math.max(...rows.map((r) => r.value), 1)
  return (
    <div class="hbars">
      {rows.map((r, i) => (
        <div key={r.label + i} class={'hrow' + (i === 0 ? ' first' : '')}>
          <div class="hhead">
            {ranked && <span class={'rank' + (i < 2 ? ' top' : '')}>{i + 1}</span>}
            <span class="hlabel">{r.label}</span><span class="hright">{r.right}</span>
          </div>
          <div class="track"><div class="fill" style={{ width: Math.max(2, Math.round((r.value * 100) / max)) + '%' }} /></div>
        </div>
      ))}
    </div>
  )
}

export interface Slice { key: string; label: string; amount: number; count?: number }

/** One bar split into parts (payment modes, channels), with a legend that names every part. */
export function Stack({ slices, colors, fmt, countWord = 'bill' }: { slices: Slice[]; colors: Record<string, string>; fmt: (v: number) => string; countWord?: string }) {
  const { show, node } = useTip()
  const shown = slices.filter((s) => s.amount > 0)
  const total = shown.reduce((a, s) => a + s.amount, 0)
  if (total <= 0) return <p class="muted small">No sales in this period.</p>
  return (
    <div>
      <div class="stack-bar" role="img" aria-label={shown.map((s) => `${s.label} ${Math.round((s.amount * 100) / total)}%`).join(', ')}>
        {shown.map((s) => {
          const pct = (s.amount * 100) / total
          return <div key={s.key} class="seg" style={{ width: pct + '%', background: colorFor(colors, s.key, slices.indexOf(s)) }}
            {...show([s.label, `${fmt(s.amount)} · ${Math.round(pct)}%` + (s.count ? ` · ${count(s.count, countWord)}` : '')])} />
        })}
      </div>
      <div class="legend-rows">
        {shown.map((s) => (
          <div key={s.key} class="legend-row">
            <i style={{ background: colorFor(colors, s.key, slices.indexOf(s)) }} />
            <span class="grow">{s.label}</span><b class="num">{fmt(s.amount)}</b><span class="muted small pct">{Math.round((s.amount * 100) / total)}%</span>
          </div>
        ))}
      </div>
      {node}
    </div>
  )
}
