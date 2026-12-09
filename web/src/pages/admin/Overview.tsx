// Today at a glance: the open day's sales, running tables, printer problems and devices. Updates live.

import { api } from '../../api'
import { ago, dateTime, money, money0, time } from '../../format'
import { useLive } from '../../live'
import type { DayRes, DeviceRow, Floor, JobStatus } from '../../types'
import { Empty, Loaded, PageHead, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'
import { kindLabel } from './Devices'

const MODES: Record<string, string> = { CASH: 'Cash', CARD: 'Card', UPI: 'UPI', CREDIT: 'Credit (dues)', WALLET: 'Wallet', ONLINE: 'Online', OTHER: 'Other' }
const modeLabel = (m: string) => MODES[m] ?? m

export function Overview() {
  const ctx = useOutlet()
  const day = useLoad(() => api.get<DayRes>(`${ctx.base}/day`), [ctx.base])
  const floor = useLoad(() => api.get<Floor>(`${ctx.base}/floor`), [ctx.base])
  const print = useLoad(() => api.get<JobStatus[]>(`${ctx.base}/print-problems`), [ctx.base])
  const devices = useLoad(() => ctx.canEdit ? api.get<DeviceRow[]>(`${ctx.base}/registered-devices`) : Promise.resolve([] as DeviceRow[]), [ctx.base, ctx.canEdit])
  useLive(ctx.live, ['day', 'bills'], day.reload)
  useLive(ctx.live, ['floor', 'bills'], floor.reload)
  useLive(ctx.live, ['print'], print.reload)

  return (
    <>
      <PageHead title={ctx.outlet.name} sub="Today at a glance. Updates by itself." />
      <div class="stack">
        <Loaded load={print}>{(jobs) => jobs.length > 0 ? (
          <div class="warn">
            <b>{jobs.length} print {jobs.length === 1 ? 'job needs' : 'jobs need'} attention.</b>{' '}
            {jobs.slice(0, 3).map((j) => `${j.title}: ${j.late ? 'waiting for the printer' : j.error || j.status}`).join(' · ')}{' '}
            {ctx.canEdit && <a href={`/o/${ctx.outletId}/kitchens`}>Check printers</a>}
          </div>
        ) : null}</Loaded>

        <Loaded load={day}>{(d) => !d.current || !d.summary ? (
          <div class="card"><h2>Day not started</h2><p class="muted">The cashier opens the day on the counter before the first bill.</p></div>
        ) : (
          <div class="card stack">
            <div class="row"><h2 class="grow" style={{ margin: 0 }}>Today</h2>
              <span class="muted small">Opened {dateTime(d.current.openedAt)} by {d.current.openedBy}</span></div>
            <div class="tiles">
              <Tile k="Net sales" v={money0(d.summary.netTotal)} />
              <Tile k="Bills" v={String(d.summary.billCount)} />
              <Tile k="Average bill" v={money0(d.summary.billCount ? Math.round(d.summary.netTotal / d.summary.billCount) : 0)} />
              <Tile k="Cash in drawer (expected)" v={money0(d.summary.expectedCash)} />
              <Tile k="Running orders" v={String(d.summary.runningOrders)} />
              <Tile k="Unpaid bills" v={String(d.summary.unpaidCount)} />
            </div>
            <div class="grid2">
              <div>
                <h3>By payment</h3>
                {d.summary.byMode.length === 0 ? <p class="muted small">No payments yet.</p> : (
                  <table class="table"><tbody>{d.summary.byMode.map((m) => <tr key={m.first}><td>{modeLabel(m.first)}</td><td class="right num">{money(m.second)}</td></tr>)}</tbody></table>
                )}
              </div>
              <div>
                <h3>Watch</h3>
                <table class="table"><tbody>
                  <tr><td>Discounts</td><td class="right num">{money(d.summary.discount)}</td></tr>
                  <tr><td>Removed bills</td><td class="right num">{d.summary.voidCount} · {money(d.summary.voidAmount)}</td></tr>
                  <tr><td>Cancelled items</td><td class="right num">{d.summary.cancelledItems} · {money(d.summary.cancelledValue)}</td></tr>
                  <tr><td>Free (NC) items</td><td class="right num">{money(d.summary.ncValue)}</td></tr>
                </tbody></table>
              </div>
            </div>
          </div>
        )}</Loaded>

        <Loaded load={floor}>{(f) => {
          const running = f.tables.filter((t) => t.order)
          const all = [...running.map((t) => ({ name: t.name, o: t.order! })), ...f.others.map((o) => ({ name: o.type === 'DELIVERY' ? 'Delivery' : o.type === 'TAKEAWAY' ? 'Takeaway' : o.type, o }))]
          return (
            <div class="card flush">
              <div class="card-head"><h2 class="grow">Running orders</h2><span class="muted small">{running.length} of {f.tables.length} tables busy</span></div>
              {all.length === 0 ? <Empty>No running orders.</Empty> : (
                <div class="scroll"><table class="table">
                  <thead><tr><th>Table / type</th><th>Order</th><th>Since</th><th>Waiter</th><th class="right">Amount</th></tr></thead>
                  <tbody>{all.map(({ name, o }) => (
                    <tr key={o.id}>
                      <td><b>{name}</b>{o.billRequested && <> <span class="badge bad">Bill asked</span></>}{o.billLabel && <> <span class="badge">{o.billLabel}</span></>}</td>
                      <td>#{o.no} · {o.itemCount} items</td>
                      <td class="small">{time(o.since)}</td>
                      <td class="small">{o.waiter}</td>
                      <td class="right num">{money(o.billTotal ?? o.amount)}</td>
                    </tr>
                  ))}</tbody>
                </table></div>
              )}
            </div>
          )
        }}</Loaded>

        {ctx.canEdit && <Loaded load={devices}>{(list) => {
          const active = list.filter((d) => d.active)
          if (active.length === 0) return <div class="note">No devices registered yet. <a href={`/o/${ctx.outletId}/devices`}>Add the counter</a></div>
          return (
            <div class="card">
              <h2>Devices</h2>
              <div class="grid3">{active.map((d) => {
                const fresh = d.lastSeen !== null && Date.now() - d.lastSeen < 5 * 60_000
                return (
                  <div key={d.id} class="row">
                    <span class={'live-dot' + (fresh ? '' : ' off')} />
                    <div class="grow"><b>{d.label}</b> {d.name}<div class="small muted">{kindLabel(d.kind)} · {ago(d.lastSeen)}</div>
                      {d.pendingOffline > 0 && <span class="badge run">{d.pendingOffline} bills to upload</span>}</div>
                  </div>
                )
              })}</div>
            </div>
          )
        }}</Loaded>}
      </div>
    </>
  )
}

const Tile = ({ k, v }: { k: string; v: string }) => <div class="tile"><div class="k">{k}</div><div class="v">{v}</div></div>
