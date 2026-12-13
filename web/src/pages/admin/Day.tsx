// The open business day and its running (X) summary. Opening and closing the day happen at the counter.

import { api } from '../../api'
import { dateTime, money } from '../../format'
import { useLive } from '../../live'
import type { DayRes, DaySummary } from '../../types'
import { Loaded, PageHead, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'

export function DayPage() {
  const o = useOutlet()
  const load = useLoad(() => api.get<DayRes>(`${o.base}/day`), [o.base])
  useLive(o.live, ['day', 'bills'], load.reload)

  return (
    <div class="stack">
      <PageHead title="Day & Z report" sub="The day is opened and closed on the counter (app or browser counter). This page shows it live.">
        <button class="btn ghost no-print" onClick={() => window.print()} disabled={!load.data?.summary && !load.data?.last}>Print</button>
      </PageHead>
      <Loaded load={load}>{(d) => d.current && d.summary
        ? <Summary s={d.summary} />
        : <>
          <div class="card stack">
            <h2>No day is open</h2>
            <p class="muted">Bills can be made after a cashier opens the day on the counter with the opening cash. When the day is closed, the counter prints the Z report.</p>
          </div>
          {d.last && <><h2 class="mt4">Last closed day</h2><Summary s={d.last} /></>}
        </>}
      </Loaded>
    </div>
  )
}

function Summary({ s }: { s: DaySummary }) {
  const wp = s.wp
  const line = (k: string, v: string, strong = false) => (
    <div class="sum" style={strong ? { fontWeight: 700 } : undefined}><span>{k}</span><span class="num">{v}</span></div>
  )
  const modes = s.byMode.reduce((a, m) => a + m.second, 0)
  return (
    <div class="stack">
      <div class="card row">
        <div class="grow">
          <h2 style={{ margin: 0 }}>{wp.closedAt ? 'Day closed' : 'Day open'} <span class={'badge ' + (wp.closedAt ? 'grey' : 'ok')}>{wp.closedAt ? 'Z report' : 'Live (X report)'}</span></h2>
          <div class="small muted">Opened {dateTime(wp.openedAt)} by {wp.openedBy} with {money(wp.openingCash)} cash
            {wp.closedAt && <> · closed {dateTime(wp.closedAt)}{wp.closedBy && ` by ${wp.closedBy}`}</>}</div>
        </div>
        {s.runningOrders > 0 && <span class="badge run">{s.runningOrders} running order{s.runningOrders > 1 ? 's' : ''}</span>}
        {s.unpaidCount > 0 && <span class="badge bad">{s.unpaidCount} unpaid bill{s.unpaidCount > 1 ? 's' : ''}</span>}
      </div>
      <div class="tiles">
        <div class="tile"><div class="k">Net sales</div><div class="v">{money(s.netTotal)}</div></div>
        <div class="tile"><div class="k">Paid bills</div><div class="v">{s.billCount}</div></div>
        <div class="tile"><div class="k">Average bill</div><div class="v">{money(s.billCount ? Math.round(s.netTotal / s.billCount) : 0)}</div></div>
        <div class="tile"><div class="k">Expected cash in drawer</div><div class="v">{money(s.expectedCash)}</div></div>
      </div>
      <div class="grid2">
        <div class="card stack" style={{ gap: 6 }}>
          <h2>Sales</h2>
          {line('Gross sales (items + charges)', money(s.grossSales))}
          {line('Discount', '−' + money(s.discount))}
          {line('GST', money(s.tax))}
          {line('Net total', money(s.netTotal), true)}
          {s.ncValue > 0 && line('Free (NC) items value', money(s.ncValue))}
        </div>
        <div class="card stack" style={{ gap: 6 }}>
          <h2>Payments</h2>
          {s.byMode.length === 0 ? <p class="muted">No payments yet.</p> : s.byMode.map((m) => line(m.first, money(m.second)))}
          {s.byMode.length > 0 && line('Total received', money(modes), true)}
        </div>
        <div class="card stack" style={{ gap: 6 }}>
          <h2>Cash drawer</h2>
          {line('Opening cash', money(wp.openingCash))}
          {line('Cash in − cash out (sales, dues, expenses)', money(s.cashIn))}
          {line('Expected in drawer', money(s.expectedCash), true)}
          {wp.countedCash != null && line('Counted at close', money(wp.countedCash))}
          {wp.countedCash != null && line('Difference', money(wp.countedCash - s.expectedCash), true)}
          {wp.note && <p class="small muted">Note: {wp.note}</p>}
        </div>
        <div class="card stack" style={{ gap: 6 }}>
          <h2>Checks</h2>
          {line('Void bills', `${s.voidCount} · ${money(s.voidAmount)}`)}
          {line('Unpaid bills', String(s.unpaidCount))}
          {line('Cancelled items', `${s.cancelledItems} · ${money(s.cancelledValue)}`)}
          {line('Running orders (all days)', String(s.runningOrders))}
        </div>
      </div>
    </div>
  )
}
