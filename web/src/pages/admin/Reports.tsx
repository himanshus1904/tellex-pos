// The 25 reports, for this outlet or all outlets, over a date range. Download as Excel or CSV, or print.

import { useState } from 'preact/hooks'
import { api, download, qs } from '../../api'
import { count, date, isoDay } from '../../format'
import type { ReportInfo, ReportTable } from '../../types'
import { ErrorBox, Field, Input, Loaded, PageHead, Select, toast, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'

export type Preset = 'today' | 'yesterday' | '7d' | '30d' | 'month' | 'lastmonth' | 'custom'
export interface Range { preset: Preset; from: string; to: string }

const PRESETS: [Preset, string][] = [
  ['today', 'Today'], ['yesterday', 'Yesterday'], ['7d', 'Last 7 days'], ['30d', 'Last 30 days'], ['month', 'This month'], ['lastmonth', 'Last month'], ['custom', 'Choose dates'],
]

/** Start and end (epoch ms, this browser's time zone) of a range; "today" ends now. */
export function rangeOf(r: Range): { from: number; to: number } {
  const start = (d: Date) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime()
  const end = (d: Date) => new Date(d.getFullYear(), d.getMonth(), d.getDate(), 23, 59, 59, 999).getTime()
  const now = new Date()
  const days = (n: number) => new Date(now.getFullYear(), now.getMonth(), now.getDate() - n)
  switch (r.preset) {
    case 'today': return { from: start(now), to: now.getTime() }
    case 'yesterday': return { from: start(days(1)), to: end(days(1)) }
    case '7d': return { from: start(days(6)), to: now.getTime() }
    case '30d': return { from: start(days(29)), to: now.getTime() }
    case 'month': return { from: new Date(now.getFullYear(), now.getMonth(), 1).getTime(), to: now.getTime() }
    case 'lastmonth': return { from: new Date(now.getFullYear(), now.getMonth() - 1, 1).getTime(), to: end(new Date(now.getFullYear(), now.getMonth(), 0)) }
    case 'custom': {
      const f = r.from ? new Date(r.from + 'T00:00:00') : now, t = r.to ? new Date(r.to + 'T00:00:00') : now
      const a = Math.min(f.getTime(), t.getTime()), b = Math.max(f.getTime(), t.getTime())
      return { from: start(new Date(a)), to: Math.min(end(new Date(b)), now.getTime()) }
    }
  }
}

export function RangePicker({ value, onValue }: { value: Range; onValue: (r: Range) => void }) {
  const today = isoDay(new Date())
  return (
    <div class="row wrap">
      <Select label="Dates" value={value.preset} options={PRESETS}
        onValue={(p) => onValue({ preset: p, from: value.from || today, to: value.to || today })} />
      {value.preset === 'custom' && <>
        <Input type="date" value={value.from} max={today} onValue={(v) => onValue({ ...value, from: v })} />
        <span class="muted">to</span>
        <Input type="date" value={value.to} max={today} onValue={(v) => onValue({ ...value, to: v })} />
      </>}
    </div>
  )
}

export function ReportsPage() {
  const ctx = useOutlet()
  const several = ctx.business.outlets.length > 1
  const catalog = useLoad(() => api.get<ReportInfo[]>('/v1/reports/catalog'), [])
  const [type, setType] = useState('SALES_SUMMARY')
  const [scope, setScope] = useState<'outlet' | 'all'>('outlet')
  const [range, setRange] = useState<Range>({ preset: 'today', from: '', to: '' })
  const [dl, setDl] = useState<unknown>(null)
  const path = () => {
    const r = rangeOf(range)
    return `/v1/businesses/${ctx.business.id}/reports/${type}` + qs({ outlets: scope === 'all' ? 'all' : ctx.outletId, from: r.from, to: r.to })
  }
  const table = useLoad(() => api.get<ReportTable>(path()), [ctx.outletId, type, scope, range.preset, range.from, range.to])
  const save = (format: 'xlsx' | 'csv') => {
    setDl(null)
    download(path() + '&format=' + format, `${type.toLowerCase()}-${isoDay(new Date())}.${format}`).then(() => toast('Downloaded'), setDl)
  }

  return (
    <>
      <PageHead title="Reports" sub="Pick a report and the dates. Money is in rupees.">
        <div class="btn-group no-print" role="group" aria-label="Export">
          <button class="btn ghost" onClick={() => save('xlsx')} disabled={!table.data}>Excel</button>
          <button class="btn ghost" onClick={() => save('csv')} disabled={!table.data}>CSV</button>
          <button class="btn ghost" onClick={() => window.print()} disabled={!table.data}>Print</button>
        </div>
      </PageHead>
      <div class="card stack no-print" style={{ marginBottom: 14 }}>
        <div class="grid3">
          <Field label="Report">
            <Loaded load={catalog}>{(list) => (
              <select class="select" value={type} onChange={(e) => setType(e.currentTarget.value)}>
                {[...new Set(list.map((r) => r.groupLabel))].map((g) => (
                  <optgroup key={g} label={g}>{list.filter((r) => r.groupLabel === g).map((r) => <option key={r.type} value={r.type}>{r.label}</option>)}</optgroup>
                ))}
              </select>
            )}</Loaded>
          </Field>
          {several && <Field label="Outlets"><Select value={scope} onValue={setScope} options={[['outlet', ctx.outlet.name], ['all', 'All outlets']]} /></Field>}
          <Field label="Dates"><RangePicker value={range} onValue={setRange} /></Field>
        </div>
        {dl ? <ErrorBox error={dl} /> : null}
      </div>
      <Loaded load={table}>{(t) => <ReportView t={t} />}</Loaded>
    </>
  )
}

export function ReportView({ t }: { t: ReportTable }) {
  const right = (i: number) => t.cols[i]?.type !== 'TEXT'
  return (
    <div class="card flush">
      <div class="card-head">
        <div class="grow"><h2 style={{ margin: 0 }}>{t.title}</h2>
          <div class="muted small">{t.outlets} · {date(t.from)}{date(t.to) !== date(t.from) ? ' to ' + date(t.to) : ''}</div></div>
        <span class="muted small">{count(t.rows.length, 'row')}</span>
      </div>
      {t.truncated && <div class="warn" style={{ margin: 12 }}>Showing the first {t.rows.length} rows. Choose fewer days to see the rest.</div>}
      {t.rows.length === 0 ? <p class="muted" style={{ padding: 16 }}>Nothing in these dates.</p> : (
        <div class="scroll"><table class="table report-table">
          <thead><tr>{t.cols.map((c, i) => <th key={i} class={right(i) ? 'num' : ''}>{c.title}</th>)}</tr></thead>
          <tbody>{t.rows.map((r, n) => <tr key={n}>{r.map((v, i) => <td key={i} class={right(i) ? 'num' : ''}>{v}</td>)}</tr>)}</tbody>
          {t.totals && <tfoot><tr>{t.totals.map((v, i) => <td key={i} class={right(i) ? 'num' : ''}>{v}</td>)}</tr></tfoot>}
        </table></div>
      )}
      {t.note && <p class="muted small" style={{ padding: '8px 16px' }}>{t.note}</p>}
    </div>
  )
}
