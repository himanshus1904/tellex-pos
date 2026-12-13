// Browser counter (a PC or tablet registered as a "browser counter"): tables, takeaway and delivery, bills, the day.
// Staff sign in with their PIN; what each one may do comes from the server.

import { useEffect, useState } from 'preact/hooks'
import { api, qs } from '../../api'
import { dateTime, money, since, time } from '../../format'
import { serverNow, useLive } from '../../live'
import type { BillBrief, BillDto, DayRes, Floor, FloorTable, JobStatus, OnlineBoard, OrderBrief, SellMenu } from '../../types'
import { OnlineList, PLATFORM, StoreSwitches, useRing } from '../../ui/online'
import { Copyright } from '../../ui/chrome'
import { Icon } from '../../ui/icons'
import { act, confirmDialog, Empty, ErrorBox, Field, Input, Loaded, Modal, MoneyInput, toast, useAction, useLoad } from '../../ui/kit'
import { DeviceGate, useDevice, withApproval } from './device'
import { OrderScreen, TYPE_LABEL } from './Order'
import { PayBill } from './Pay'

type View = { v: 'floor' } | { v: 'online' } | { v: 'order'; type: string; table: FloorTable | null; orderId: string | null } | { v: 'bills' } | { v: 'day' }

export function PosApp() {
  return <DeviceGate kinds={['POS_WEB', 'COUNTER', 'MAIN']} needsStaff={true}><Pos /></DeviceGate>
}

function Pos() {
  const d = useDevice()
  const [view, setView] = useState<View>({ v: 'floor' })
  const menu = useLoad(() => api.get<SellMenu>('/v1/pos/menu'), [])
  useLive('/v1/live', ['menu'], menu.reload)
  const problems = useLoad(() => api.get<JobStatus[]>('/v1/pos/print/problems'), [])
  const up = useLive('/v1/live', ['print'], problems.reload)
  const hasOnline = d.hello.entitlement.addons.includes('ONLINE')
  const online = useLoad(() => hasOnline ? api.get<OnlineBoard>('/v1/pos/online') : Promise.resolve(null), [hasOnline])
  useLive(hasOnline ? '/v1/live' : null, ['online'], online.reload)
  // the live socket brings news at once; this is only a safety net if a ping is missed
  useEffect(() => { if (!hasOnline) return; const t = window.setInterval(online.reload, 30_000); return () => window.clearInterval(t) }, [hasOnline, online.reload])
  const waiting = (online.data?.orders ?? []).filter((o) => o.state === 'NEW')
  const ring = useRing(waiting.length > 0 && d.can('ACCEPT_ONLINE_ORDER'))

  return (
    <div class="pos">
      <div class="pos-bar">
        <img class="pos-mark" src="/mark.svg" alt="" />
        <h1>{d.hello.outletName}</h1>
        <span class="badge grey">{d.hello.label}</span>
        <nav class="pos-nav" aria-label="Counter">
          <button class={'btn ghost small' + (view.v === 'floor' ? ' on' : '')} onClick={() => setView({ v: 'floor' })}>Tables</button>
          <button class={'btn ghost small' + (view.v === 'order' && view.type === 'TAKEAWAY' ? ' on' : '')} onClick={() => setView({ v: 'order', type: 'TAKEAWAY', table: null, orderId: null })}>+ Takeaway</button>
          <button class={'btn ghost small' + (view.v === 'order' && view.type === 'DELIVERY' ? ' on' : '')} onClick={() => setView({ v: 'order', type: 'DELIVERY', table: null, orderId: null })}>+ Delivery</button>
          {hasOnline && online.data?.connected && <button class={'btn small ' + (waiting.length ? 'danger' : 'ghost') + (view.v === 'online' ? ' on' : '')} onClick={() => setView({ v: 'online' })}>
            Online{waiting.length > 0 ? ` (${waiting.length} new)` : ''}</button>}
          <button class={'btn ghost small' + (view.v === 'bills' ? ' on' : '')} onClick={() => setView({ v: 'bills' })}>Bills</button>
          {d.can('MANAGE_DAY') && <button class={'btn ghost small' + (view.v === 'day' ? ' on' : '')} onClick={() => setView({ v: 'day' })}>Day</button>}
        </nav>
        <span class="grow" />
        {(problems.data?.length ?? 0) > 0 && <PrintProblems list={problems.data!} reload={problems.reload} />}
        <span class={'live-dot' + (up ? '' : ' off')} title={up ? 'Live' : 'Reconnecting'} />
        <span class="pos-user">{d.staff?.name}</span>
        <button class="btn ghost small" onClick={() => void d.lock()}><Icon name="lock" size={15} />Lock</button>
      </div>
      {(waiting.length > 0 && view.v !== 'online') || ring.blocked ? (
        <button class="online-banner" onClick={() => { ring.unlock(); if (waiting.length > 0) setView({ v: 'online' }) }}>
          <Icon name="bell" size={18} />
          {waiting.length > 0 && view.v !== 'online'
            ? `New ${[...new Set(waiting.map((o) => PLATFORM[o.platform] ?? 'online'))].join(', ')} order${waiting.length > 1 ? 's' : ''}: tap to see`
            : 'Tap here to turn on the sound for new online orders'}
          {ring.blocked && waiting.length > 0 && view.v !== 'online' && <span class="small">· also turns on the sound</span>}
        </button>
      ) : null}
      <div class="pos-body">
        {!menu.data ? <div class="floor"><Loaded load={menu}>{() => null}</Loaded></div>
          : view.v === 'order' ? <OrderScreen key={(view.orderId ?? '') + (view.table?.id ?? '') + view.type} menu={menu.data} type={view.type} tableId={view.table?.id ?? null}
              tableName={view.table?.name ?? null} orderId={view.orderId} onClose={() => setView({ v: 'floor' })} />
          : view.v === 'online' ? <OnlineView board={online.data ?? null} reload={online.reload} ring={ring} />
          : view.v === 'bills' ? <Bills />
          : view.v === 'day' ? <DayView />
          : <FloorView open={(type, table, orderId) => setView({ v: 'order', type, table, orderId })} />}
      </div>
      <Copyright class="pos-foot" />
    </div>
  )
}

function FloorView({ open }: { open: (type: string, table: FloorTable | null, orderId: string | null) => void }) {
  const floor = useLoad(() => api.get<Floor>('/v1/pos/floor'), [])
  useLive('/v1/live', ['floor', 'bills', 'kitchen', 'day'], floor.reload)
  const [area, setArea] = useState('')
  const [now, setNow] = useState(Date.now())
  useEffect(() => { const t = window.setInterval(() => setNow(Date.now()), 30_000); return () => window.clearInterval(t) }, [])
  return (
    <div class="floor">
      <Loaded load={floor}>{(f) => {
        const skew = f.serverTime - Date.now()
        const tables = f.tables.filter((t) => !area || t.areaId === area)
        return (
          <div class="stack">
            {!f.dayOpen && <div class="warn">The day is not started. Start it in Day before taking orders.</div>}
            {f.areas.length > 1 && <div class="pill-row">
              <button class={'pill' + (!area ? ' on' : '')} onClick={() => setArea('')}>All</button>
              {f.areas.map((a) => <button key={a.id} class={'pill' + (area === a.id ? ' on' : '')} onClick={() => setArea(a.id)}>{a.name}</button>)}
            </div>}
            <div class="tables">
              {tables.map((t) => {
                const o = t.order
                const cls = !o ? '' : o.billId ? ' billed' : ' busy'
                return (
                  <button key={t.id} data-testid="table" class={'tbl' + cls + (o?.billRequested ? ' ask' : '')} onClick={() => open('DINE_IN', t, o?.id ?? null)}>
                    <b>{t.name}</b>
                    {o ? <>
                      <span class="num">{money(o.billTotal ?? o.amount)}</span>
                      <span class="small muted">{since(o.since, now + skew)}{o.waiter ? ' · ' + o.waiter : ''}</span>
                      {o.readyKots > 0 && <span class="badge ok">ready</span>}
                      {o.billRequested && !o.billId && <span class="badge bad">bill asked</span>}
                    </> : <span class="small muted">{t.capacity} seats</span>}
                  </button>
                )
              })}
              {tables.length === 0 && <p class="muted">No tables. Add tables in the website: Tables & delivery.</p>}
            </div>
            {f.others.length > 0 && <>
              <h2>Takeaway, delivery & online</h2>
              <div class="tables">{f.others.map((o: OrderBrief) => (
                <button key={o.id} data-testid="open-order" class={'tbl' + (o.billId ? ' billed' : ' busy')} onClick={() => open(o.type, null, o.id)}>
                  <b>#{o.no} · {TYPE_LABEL[o.type] ?? o.type}</b>
                  <span class="num">{money(o.billTotal ?? o.amount)}</span>
                  <span class="small muted">{o.customerName || o.platformRef || since(o.since, now + skew)}</span>
                  {o.readyKots > 0 && <span class="badge ok">ready</span>}
                </button>
              ))}</div>
            </>}
          </div>
        )
      }}</Loaded>
    </div>
  )
}

function Bills() {
  const [status, setStatus] = useState('')
  const [q, setQ] = useState('')
  const bills = useLoad(() => api.get<BillBrief[]>('/v1/pos/bills' + qs({ status, q: q.trim() || undefined, from: Date.now() - 36 * 3_600_000 })), [status, q])
  useLive('/v1/live', ['bills'], bills.reload)
  const [open, setOpen] = useState<string | null>(null)
  return (
    <div class="floor">
      <div class="row" style={{ marginBottom: 10 }}>
        <div class="pill-row">{[['', 'All'], ['UNPAID', 'Unpaid'], ['PAID', 'Paid'], ['VOID', 'Void']].map(([k, l]) =>
          <button key={k} class={'pill' + (status === k ? ' on' : '')} onClick={() => setStatus(k!)}>{l}</button>)}</div>
        <Input value={q} onValue={setQ} placeholder="Bill no., table or customer" />
      </div>
      <Loaded load={bills}>{(list) => list.length === 0 ? <Empty>No bills in the last 36 hours.</Empty> : (
        <div class="card flush"><table class="table">
          <thead><tr><th>Bill</th><th>Time</th><th>Type</th><th>Table / customer</th><th class="right">Total</th><th>Paid by</th><th>Status</th></tr></thead>
          <tbody>{list.map((b) => (
            <tr key={b.id} class="click" onClick={() => setOpen(b.id)}>
              <td><b>{b.label}</b></td><td>{time(b.createdAt)}</td><td>{TYPE_LABEL[b.type] ?? b.type}</td><td>{b.table || b.customer}</td>
              <td class="right num">{money(b.total)}</td><td>{b.paidModes}</td>
              <td><span class={'badge ' + (b.status === 'PAID' ? 'ok' : b.status === 'UNPAID' ? 'run' : 'bad')}>{b.status.toLowerCase()}</span></td>
            </tr>
          ))}</tbody>
        </table></div>
      )}</Loaded>
      {open && <BillModal id={open} onClose={() => { setOpen(null); bills.reload() }} />}
    </div>
  )
}

function BillModal({ id, onClose }: { id: string; onClose: () => void }) {
  const bill = useLoad(() => api.get<BillDto>(`/v1/pos/bills/${id}`), [id])
  const [paying, setPaying] = useState(false)
  const [voiding, setVoiding] = useState(false)
  const b = bill.data
  return (
    <Modal title={b ? 'Bill ' + b.brief.label : 'Bill'} onClose={onClose} foot={b && <>
      <button class="btn ghost" onClick={() => void act(() => api.post(`/v1/pos/bills/${id}/reprint`), 'Sent to printer')}>Print again</button>
      {b.brief.status !== 'VOID' && <button class="btn danger ghost" onClick={() => setVoiding(true)}>Cancel bill</button>}
      {b.brief.status === 'UNPAID' && <button class="btn ok" onClick={() => setPaying(true)}>Take payment</button>}
    </>}>
      <Loaded load={bill}>{(b) => (
        <div class="stack" style={{ gap: 4 }}>
          <div class="small muted">{dateTime(b.brief.createdAt)} · {TYPE_LABEL[b.brief.type] ?? b.brief.type}{b.brief.table ? ' · ' + b.brief.table : ''}{b.brief.customer ? ' · ' + b.brief.customer : ''}</div>
          {b.lines.map((l, i) => <div key={i} class="sum small"><span>{l.qty} × {l.name}{l.detail ? ' (' + l.detail + ')' : ''}</span><span class="num">{money(l.amount)}</span></div>)}
          <hr style={{ border: 0, borderTop: '1px solid var(--line)', width: '100%' }} />
          {b.discount > 0 && <div class="sum small"><span>Discount {b.discountLabel}</span><span class="num">−{money(b.discount)}</span></div>}
          {b.charges.map((c) => <div key={c.label} class="sum small"><span>{c.label}</span><span class="num">{money(c.amount)}</span></div>)}
          <div class="sum small muted"><span>GST</span><span class="num">{money(b.cgst + b.sgst + b.igst)}</span></div>
          <div class="sum total"><span>Total</span><span class="num">{money(b.brief.total)}</span></div>
          {b.payments.map((p, i) => <div key={i} class="sum small"><span>{p.mode}{p.reference ? ' · ' + p.reference : ''}</span><span class="num">{money(p.amount)}</span></div>)}
          {b.voidReason && <div class="err">Cancelled: {b.voidReason}</div>}
          {b.print.filter((j) => j.status !== 'PRINTED').map((j) => <div key={j.id} class="warn small">Printing: {j.late ? 'printer offline' : j.status.toLowerCase()} {j.error}</div>)}
        </div>
      )}</Loaded>
      {paying && b && <PayBill billId={id} onClose={() => { setPaying(false); bill.reload() }} onPaid={() => { setPaying(false); bill.reload() }} />}
      {voiding && b && <VoidModal id={id} onClose={() => setVoiding(false)} onDone={() => { setVoiding(false); bill.reload() }} />}
    </Modal>
  )
}

function VoidModal({ id, onClose, onDone }: { id: string; onClose: () => void; onDone: () => void }) {
  const [reason, setReason] = useState('')
  const [reopen, setReopen] = useState(false)
  const a = useAction()
  const go = () => a.run(async () => {
    const r = await withApproval((approval) => api.post(`/v1/pos/bills/${id}/void`, { reason: reason.trim(), reopen, approval }))
    if (r) { toast('Bill cancelled'); onDone() }
  })
  return (
    <Modal title="Cancel this bill" onClose={onClose} foot={<><button class="btn ghost" onClick={onClose}>Back</button><button class="btn danger" disabled={a.busy || !reason.trim()} onClick={() => void go()}>Cancel bill</button></>}>
      <Field label="Reason"><Input value={reason} onValue={setReason} maxLength={100} autoFocus /></Field>
      <label class="check"><input type="checkbox" checked={reopen} onChange={(e) => setReopen(e.currentTarget.checked)} />Open the order again (to change items and bill again)</label>
      <ErrorBox error={a.error} />
    </Modal>
  )
}

function PrintProblems({ list, reload }: { list: JobStatus[]; reload: () => void }) {
  const [open, setOpen] = useState(false)
  return <>
    <button class="btn danger small" onClick={() => setOpen(true)}>Printing: {list.length} problem{list.length > 1 ? 's' : ''}</button>
    {open && <Modal title="Printing problems" onClose={() => setOpen(false)}>
      {list.map((j) => (
        <div key={j.id} class="row card" style={{ padding: 10 }}>
          <div class="grow"><b>{j.title}</b><div class="small muted">{j.printer || 'no printer'} · {j.late ? 'printer offline (not picked up)' : j.status.toLowerCase()} {j.error}</div></div>
          <button class="btn small" onClick={() => void act(() => api.post(`/v1/pos/print/${j.id}/retry`), 'Sent again').then(reload)}>Retry</button>
          <button class="link danger small" onClick={async () => { if (await confirmDialog('Stop this print job?', <p>Nothing will be printed for it.</p>, 'Stop')) void act(() => api.post(`/v1/pos/print/${j.id}/cancel`)).then(reload) }}>Stop</button>
        </div>
      ))}
      {list.length === 0 && <Empty>No problems.</Empty>}
    </Modal>}
  </>
}

function DayView() {
  const day = useLoad(() => api.get<DayRes>('/v1/pos/day'), [])
  useLive('/v1/live', ['day', 'bills'], day.reload)
  const [cash, setCash] = useState<number | null>(0)
  // counted cash starts empty: closing right after opening must not file a shortfall by accident
  const [counted, setCounted] = useState<number | null>(null)
  const [note, setNote] = useState('')
  const a = useAction()
  const openDay = () => a.run(() => api.post('/v1/pos/day/open', { openingCash: cash ?? 0 }).then(day.reload), 'Day started')
  const closeDay = () => a.run(async () => {
    if (counted === null) return
    if (!(await confirmDialog('Close the day?', <p>The Z report prints. Bills can't be made until the day is started again.</p>, 'Close day'))) return
    if (!(await withApproval(() => api.post('/v1/pos/day/close', { countedCash: counted, note: note.trim() })))) return
    toast('Day closed')
    day.reload()
  })
  return (
    <div class="floor">
      <Loaded load={day}>{(r) => !r.current ? (
        <div class="card stack" style={{ maxWidth: 420 }}>
          <h2>Start the day</h2>
          <Field label="Cash in the drawer now"><MoneyInput paise={cash} onPaise={setCash} /></Field>
          <ErrorBox error={a.error} />
          <button class="btn big" disabled={a.busy || cash === null} onClick={() => void openDay()}>Start day</button>
        </div>
      ) : (
        <div class="stack" style={{ maxWidth: 760 }}>
          <div class="muted">Started {dateTime(r.current.openedAt)} by {r.current.openedBy} · opening cash {money(r.current.openingCash)}</div>
          {r.summary && <div class="tiles">
            {([['Net sales', r.summary.netTotal], ['Bills', null], ['Expected cash', r.summary.expectedCash], ['Discount', r.summary.discount]] as [string, number | null][]).map(([k, v]) =>
              <div key={k} class="tile"><div class="k">{k}</div><div class="v">{v === null ? r.summary!.billCount : money(v)}</div></div>)}
          </div>}
          {r.summary && <div class="card">{r.summary.byMode.map((m) => <div key={m.first} class="sum"><span>{m.first}</span><span class="num">{money(m.second)}</span></div>)}
            {r.summary.runningOrders > 0 && <div class="warn" style={{ marginTop: 8 }}>{r.summary.runningOrders} order(s) still running.</div>}
            {r.summary.unpaidCount > 0 && <div class="warn" style={{ marginTop: 8 }}>{r.summary.unpaidCount} bill(s) unpaid.</div>}</div>}
          <div class="row"><button class="btn ghost" onClick={() => void act(() => api.post('/v1/pos/day/x-report'), 'X report sent to printer')}>Print X report</button></div>
          <div class="card stack">
            <h2>Close the day</h2>
            <Field label="Cash counted in the drawer"><MoneyInput paise={counted} onPaise={setCounted} /></Field>
            <Field label="Note (optional)"><Input value={note} onValue={setNote} maxLength={200} /></Field>
            <ErrorBox error={a.error} />
            <button class="btn danger" disabled={a.busy || counted === null} onClick={() => void closeDay()}>Close day & print Z report</button>
          </div>
        </div>
      )}</Loaded>
    </div>
  )
}

function OnlineView({ board, reload, ring }: { board: OnlineBoard | null; reload: () => void; ring: ReturnType<typeof useRing> }) {
  const d = useDevice()
  // the platform's deadline is in server time: count down against the server's clock, not this computer's
  const [now, setNow] = useState(serverNow('/v1/live'))
  useEffect(() => { const t = window.setInterval(() => setNow(serverNow('/v1/live')), 1000); return () => window.clearInterval(t) }, [])
  if (!board) return <div class="floor"><p class="muted">Loading…</p></div>
  if (!board.connected) return <div class="floor"><Empty>Zomato / Swiggy is not connected for this outlet. The owner connects it in the website: Integrations.</Empty></div>
  const paths = { act: (id: number) => `/v1/pos/online/${id}/action`, store: '/v1/pos/online/store' }
  return (
    <div class="floor stack">
      <div class="row" style={{ flexWrap: 'wrap', gap: 10 }}>
        <h2 class="grow" style={{ margin: 0 }}>Zomato & Swiggy</h2>
        <StoreSwitches board={board} paths={paths} canPause={d.can('ACCEPT_ONLINE_ORDER')} reload={reload} withApproval={withApproval} />
        <button class="btn ghost small" onClick={() => ring.setMuted(!ring.muted)}>{ring.muted ? 'Sound off' : 'Sound on'}</button>
      </div>
      {!board.enabled && <div class="warn">Online orders are switched off in the website.</div>}
      {board.status === 'FAILED' && <div class="warn">The integrator is not answering: {board.statusMsg || 'check the connection in the website.'}</div>}
      {board.autoAccept && <p class="small muted">Auto-accept is on: orders nobody answers are accepted by DineX.</p>}
      <OnlineList board={board} paths={paths} canAct={d.can('ACCEPT_ONLINE_ORDER')} reload={reload} now={now} withApproval={withApproval} />
    </div>
  )
}
