// Sales dashboard: one business day of this outlet (the same numbers as its X/Z report), or a date range over this
// outlet or all of them. Updates by itself while it shows the present.

import type { ComponentChildren } from 'preact'
import { useState } from 'preact/hooks'
import { api, qs } from '../../api'
import { count, dateTime, money, money0, pct, time } from '../../format'
import { useLive } from '../../live'
import type { Dashboard, DashPeriod } from '../../types'
import { CHANNEL_COLORS, Columns, HBars, MODE_COLORS, Stack } from '../../ui/charts'
import { Loaded, PageHead, Select, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'
import { RangePicker, type Range, rangeOf } from './Reports'

type Scope = 'outlet' | 'all'

export function DashboardPage() {
  const ctx = useOutlet()
  const several = ctx.business.outlets.length > 1
  const [scope, setScope] = useState<Scope>('outlet')
  // "day:<period id or ''>" for a business day of this outlet, or a date range
  const [when, setWhen] = useState<string>('day:')
  const [range, setRange] = useState<Range>({ preset: 'today', from: '', to: '' })
  const dayMode = scope === 'outlet' && when.startsWith('day:')
  // the business days to choose from (only day answers carry them)
  const [periods, setPeriods] = useState<DashPeriod[]>([])

  const dash = useLoad(() => {
    if (dayMode) return api.get<Dashboard>(`${ctx.base}/dashboard` + qs({ period: when.slice(4) || undefined })).then((d) => { if (d.periods.length) setPeriods(d.periods); return d })
    const r = rangeOf(range)
    return api.get<Dashboard>(`/v1/businesses/${ctx.business.id}/dashboard` + qs({ outlets: scope === 'all' ? 'all' : ctx.outletId, from: r.from, to: r.to }))
  }, [ctx.base, scope, when, range.preset, range.from, range.to])
  useLive(ctx.live, ['bills', 'day', 'floor'], () => { if (dash.data && (dash.data.dayOpen || dash.data.to >= Date.now() - 5 * 60_000)) dash.reload() })

  return (
    <>
      <PageHead title="Sales dashboard" sub={dayMode ? 'A business day of this outlet: the same numbers as its X / Z report.' : 'Bills counted by the time they were made.'}>
        {several && <Select label="Outlets" value={scope} onValue={(v) => { setScope(v as Scope); if (v === 'all') setWhen('range') }}
          options={[['outlet', 'This outlet'], ['all', 'All outlets']]} />}
        {scope === 'outlet' && <Select label="Show" value={when.startsWith('day:') ? when : 'range'} onValue={setWhen}
          options={[['day:', 'Current business day'], ...periods.filter((p) => p.to != null).slice(0, 14).map((p): [string, string] => [p.id.replace('wp:', 'day:'), p.label]), ['range', 'Dates…']]} />}
      </PageHead>
      {!dayMode && <div class="card" style={{ marginBottom: 14 }}><RangePicker value={range} onValue={setRange} /></div>}
      <Loaded load={dash}>{(d) => <DashboardView d={d} />}</Loaded>
    </>
  )
}

function Delta({ now, before, label }: { now: number; before?: number | null; label: string }) {
  if (before == null || !(before > 0)) return <div class="muted small">No earlier sales to compare</div>
  const p = Math.round(((now - before) * 100) / before)
  return <div class="small"><span class={'delta ' + (p >= 0 ? 'up' : 'down')}>{p >= 0 ? '▲' : '▼'} {Math.abs(p)}%</span> <span class="muted">{label} ({money0(before)})</span></div>
}

const Tile = ({ k, v, children }: { k: string; v: string; children?: ComponentChildren }) =>
  <div class="tile"><div class="k">{k}</div><div class="v">{v}</div>{children}</div>

export function DashboardView({ d }: { d: Dashboard }) {
  const overCap = d.discountCapBps > 0 && d.discountPctBps > d.discountCapBps
  return (
    <div class="stack">
      <div class="muted small">
        {d.outlet}{d.periodLabel ? ` · ${d.periodLabel}` : ''}
        {d.dayOpen && d.openedAt ? ` · day opened ${dateTime(d.openedAt)}${d.openedBy ? ' by ' + d.openedBy : ''}` : ''} · updated {time(d.updatedAt)}
      </div>
      <div class="tiles quad">
        <Tile k="Net sales" v={money0(d.net)}><Delta now={d.net} before={d.compareNet} label={d.compareLabel} /></Tile>
        <Tile k="Bills" v={String(d.bills)} />
        <Tile k="Average bill" v={money0(d.avg)}>{d.avgTarget > 0 && <div class="small muted">Target {money0(d.avgTarget)}</div>}</Tile>
        {d.dayOpen && <Tile k="Running now" v={count(d.runningOrders, 'order')}><div class="small muted">{money0(d.runningValue)} · {d.tablesBusy}/{d.tablesTotal} tables busy</div></Tile>}
        <Tile k="Discount" v={money0(d.discount)}><div class={'small ' + (overCap ? 'delta down' : 'muted')}>{pct(d.discountPctBps)} of sales{d.discountCapBps ? ` (limit ${pct(d.discountCapBps)})` : ''}</div></Tile>
        <Tile k="Tax" v={money0(d.tax)}><div class="small muted">{d.gstSlabLabel} · sales after tax {money0(d.netAfterTax)}</div></Tile>
        <Tile k="Cancelled items" v={String(d.cancelledItems)}><div class="small muted">{money0(d.cancelledValue)}</div></Tile>
        <Tile k="Removed bills" v={String(d.voids)}><div class="small muted">{money0(d.voidValue)}</div></Tile>
      </div>

      <div class="card">
        <h2>Sales by hour</h2>
        <Columns title="Sales by hour" fmt={money0} points={d.hourly.map((h) => ({
          label: String(h.hour).padStart(2, '0'), value: h.sales, strong: h.peak,
          tip: [`${String(h.hour).padStart(2, '0')}:00–${String((h.hour + 1) % 24).padStart(2, '0')}:00${h.peak ? ' (peak)' : ''}`, money(h.sales), count(h.bills, 'bill')],
        }))} />
        {d.hourly.length > 0 && <details class="small"><summary>Show as a table</summary>
          <table class="table report-table"><thead><tr><th>Hour</th><th class="num">Bills</th><th class="num">Sales</th></tr></thead>
            <tbody>{d.hourly.map((h) => <tr key={h.hour}><td>{String(h.hour).padStart(2, '0')}:00</td><td class="num">{h.bills}</td><td class="num">{money(h.sales)}</td></tr>)}</tbody></table>
        </details>}
      </div>

      <div class="grid2">
        <div class="card"><h2>Payments</h2><Stack slices={d.byMode} colors={MODE_COLORS} fmt={money0} /></div>
        <div class="card"><h2>Order types</h2><Stack slices={d.channelMix} colors={CHANNEL_COLORS} fmt={money0} /></div>
      </div>

      <div class="grid2">
        <div class="card"><h2>Top items</h2>
          <HBars ranked rows={d.topItems.map((i) => ({ label: i.name, value: i.qty, right: `${i.qty} · ${money0(i.amount)}` }))} />
          <p class="muted small">By quantity. Amount before discount and tax.</p>
        </div>
        {d.cashKnown ? (
          <div class="card"><h2>Cash drawer</h2>
            <table class="table"><tbody>
              <tr><td>Opening cash</td><td class="right num">{money(d.openingCash)}</td></tr>
              <tr><td>+ Cash sales</td><td class="right num">{money(d.cashSales)}</td></tr>
              <tr><td>− Cash expenses</td><td class="right num">{money(d.cashOut)}</td></tr>
              {d.otherCash !== 0 && <tr><td>{d.otherCash > 0 ? '+' : '−'} Other cash (dues received, wallet top-ups…)</td><td class="right num">{money(Math.abs(d.otherCash))}</td></tr>}
              <tr><td><b>Expected in the drawer</b></td><td class="right num"><b>{money(d.expectedCash)}</b></td></tr>
            </tbody></table>
          </div>
        ) : <div class="card"><h2>Cash drawer</h2><p class="muted small">Shown for one outlet's business day.</p></div>}
      </div>

      <div class="card flush">
        <div class="card-head"><h2 class="grow">Cancelled items</h2><span class="muted small">Latest {d.cancelLog.length}</span></div>
        {d.cancelLog.length === 0 ? <p class="muted small" style={{ padding: '0 16px 12px' }}>None. Good.</p> : (
          <div class="scroll"><table class="table">
            <thead><tr><th>Time</th><th>Item</th><th class="right">Value</th><th>Reason</th><th>By</th><th>Table</th></tr></thead>
            <tbody>{d.cancelLog.map((c, i) => (
              <tr key={i}><td class="small">{dateTime(c.at)}</td><td>{c.qty} × {c.item}</td><td class="right num">{money(c.value)}</td><td class="small">{c.reason}</td><td class="small">{c.by}</td><td class="small">{c.table}</td></tr>
            ))}</tbody>
          </table></div>
        )}
      </div>
    </div>
  )
}
