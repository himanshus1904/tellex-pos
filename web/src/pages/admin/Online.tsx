// Integrations → Zomato & Swiggy. Orders come in through the restaurant's own integrator account (aggregator
// middleware); this page connects it, shows the live orders (same rules as the counter), pushes the menu, switches
// items and the store on/off, and lists the calls made to the integrator with a retry for failed ones.

import { useEffect, useState } from 'preact/hooks'
import { api, qs } from '../../api'
import { ago, dateTime, isoDay, money, time } from '../../format'
import { serverNow, useLive } from '../../live'
import type { AggCall, AggOrder, ChannelRes, CheckRes, ItemRow, MenuAdmin, OnlineBoard, OnlineDetail, Prices } from '../../types'
import { PLATFORM, STATE, OnlineList, StoreSwitches, useRing } from '../../ui/online'
import { act, Check, confirmDialog, Drawer, Empty, ErrorBox, Field, Input, Loaded, Modal, PageHead, Select, Tabs, toast, useAction, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'
import { useServerInfo } from '../../server'

type Tab = 'orders' | 'history' | 'connection' | 'menu' | 'calls'

const PROVIDERS: [string, string][] = [['URBANPIPER', 'UrbanPiper'], ['GENERIC', 'Other integrator (standard format)']]
/** Test servers only: a pretend integrator, so the whole flow can be tried without a real account. */
const TEST_PROVIDER: [string, string] = ['TEST', 'Test integrator (test server only)']
const isTestOrder = (o: AggOrder) => o.externalId.startsWith('TEST-')
const STATUS: Record<string, [string, string]> = {
  OK: ['Connected', 'ok'], FAILED: ['Not working', 'bad'], NOT_CHECKED: ['Not tested yet', 'run'], NEW: ['Not tested yet', 'run'],
}

export function OnlinePage() {
  const ctx = useOutlet()
  const [tab, setTab] = useState<Tab>('orders')
  if (!ctx.outlet.addons.includes('ONLINE')) {
    return (
      <>
        <PageHead title="Zomato & Swiggy" />
        <div class="card"><p>Online orders are not switched on for this outlet.</p>
          <p class="muted small">Ask DineX support to switch on online orders. After that you can connect your integrator account here and orders will reach your counters and kitchen by themselves.</p></div>
      </>
    )
  }
  return (
    <>
      <PageHead title="Zomato & Swiggy" sub="Online orders reach every counter and print the KOT. Accept, reject and mark ready here or at the counter." />
      <Tabs tabs={[['orders', 'Live orders'], ['history', 'Past orders'], ['connection', 'Connection'], ['menu', 'Menu & items'], ['calls', 'Calls to integrator']]} on={tab} set={setTab} />
      {tab === 'orders' ? <LiveOrders />
        : tab === 'history' ? <History />
        : tab === 'connection' ? <Connection />
        : tab === 'menu' ? <MenuPush />
        : <Calls />}
    </>
  )
}

// ---------------------------------------------------------------- live orders

function LiveOrders() {
  const ctx = useOutlet()
  const load = useLoad(() => api.get<OnlineBoard>(`${ctx.base}/online`), [ctx.base])
  useLive(ctx.live, ['online'], load.reload)
  const [now, setNow] = useState(serverNow(ctx.live))
  const [open, setOpen] = useState<number | null>(null)
  useEffect(() => {
    const t = window.setInterval(() => setNow(serverNow(ctx.live)), 1000)
    const p = window.setInterval(load.reload, 30_000)   // the live socket may be reconnecting; never miss an order for long
    return () => { window.clearInterval(t); window.clearInterval(p) }
  }, [ctx.live, load.reload])
  const waiting = (load.data?.orders ?? []).filter((o) => o.state === 'NEW').length
  const ring = useRing(ctx.canEdit && waiting > 0)
  const paths = { act: (id: number) => `${ctx.base}/online/orders/${id}/action`, store: `${ctx.base}/online/store` }
  return (
    <Loaded load={load}>{(b) => (
      <div class="stack">
        {!b.connected ? <div class="warn">Not connected yet. Open <b>Connection</b> to add your integrator account.</div>
          : !b.enabled ? <div class="warn">The connection is switched off. Orders are not being received.</div>
          : b.status === 'FAILED' ? <div class="warn">The integrator is not answering: {b.statusMsg || 'check the connection.'}</div> : null}
        {ring.blocked && <div class="online-banner"><span class="grow">New order! Tap to turn on the sound alarm.</span><button class="btn small" onClick={ring.unlock}>Turn on sound</button></div>}
        <div class="row" style={{ flexWrap: 'wrap' }}>
          <StoreSwitches board={b} paths={paths} canPause={ctx.canEdit} reload={load.reload} />
          <span class="grow" />
          {b.autoAccept && <span class="badge ok">Auto-accept on</span>}
          {waiting > 0 && ctx.canEdit && <button class="btn ghost small" onClick={() => ring.setMuted(!ring.muted)}>{ring.muted ? 'Sound off' : 'Mute alarm'}</button>}
        </div>
        {b.provider === 'TEST' && ctx.canEdit && <TestOrders reload={load.reload} />}
        <OnlineList board={b} paths={paths} canAct={ctx.canEdit} reload={load.reload} now={now} onOpen={(o) => setOpen(o.id)} />
        {open !== null && <Detail id={open} onClose={() => setOpen(null)} />}
      </div>
    )}</Loaded>
  )
}

/** Test servers: send a pretend Zomato or Swiggy order, which rings and flows exactly like a real one. */
function TestOrders({ reload }: { reload: () => void }) {
  const ctx = useOutlet()
  const a = useAction()
  const send = (platform: 'zomato' | 'swiggy') => a.run(async () => {
    await api.post(`${ctx.base}/online/test-order`, { platform })
    reload()
  }, 'Test order sent')
  return (
    <div class="card stack">
      <div class="row" style={{ flexWrap: 'wrap' }}>
        <b class="grow">Test orders</b>
        <button class="btn ghost small" disabled={a.busy} onClick={() => void send('zomato')}>Send a Zomato test order</button>
        <button class="btn ghost small" disabled={a.busy} onClick={() => void send('swiggy')}>Send a Swiggy test order</button>
      </div>
      <p class="small muted">A pretend order of 1–3 items from your menu. It rings on the counters like a real one; accept it to print the KOT. Open it to play the rider or the customer.</p>
      <ErrorBox error={a.error} />
    </div>
  )
}

// ---------------------------------------------------------------- history

type Preset = 'today' | 'yesterday' | 'week' | 'month' | 'custom'
function range(p: Preset, fromDay: string, toDay: string): [number, number] {
  const midnight = (d: Date) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime()
  const addDays = (ms: number, n: number) => { const d = new Date(ms); d.setDate(d.getDate() + n); return d.getTime() }
  const today = midnight(new Date())
  switch (p) {
    case 'today': return [today, addDays(today, 1)]
    case 'yesterday': return [addDays(today, -1), today]
    case 'week': return [addDays(today, -6), addDays(today, 1)]
    case 'month': return [addDays(today, -29), addDays(today, 1)]
    case 'custom': {
      const f = fromDay ? new Date(fromDay + 'T00:00').getTime() : today
      const t = toDay ? addDays(new Date(toDay + 'T00:00').getTime(), 1) : addDays(today, 1)
      return [f, Math.max(t, addDays(f, 1))]
    }
  }
}

function History() {
  const ctx = useOutlet()
  const [preset, setPreset] = useState<Preset>('today')
  const [fromDay, setFromDay] = useState(isoDay(new Date()))
  const [toDay, setToDay] = useState(isoDay(new Date()))
  const [platform, setPlatform] = useState('')
  const [open, setOpen] = useState<number | null>(null)
  const [from, to] = range(preset, fromDay, toDay)
  const load = useLoad(() => api.get<AggOrder[]>(`${ctx.base}/online/orders${qs({ from, to })}`), [ctx.base, from, to])
  return (
    <div class="stack">
      <div class="row" style={{ flexWrap: 'wrap' }}>
        <Select value={preset} onValue={setPreset} label="Dates" options={[['today', 'Today'], ['yesterday', 'Yesterday'], ['week', 'Last 7 days'], ['month', 'Last 30 days'], ['custom', 'Choose dates']]} />
        {preset === 'custom' && <>
          <Input type="date" value={fromDay} onValue={setFromDay} max={toDay} />
          <span class="muted">to</span>
          <Input type="date" value={toDay} onValue={setToDay} min={fromDay} />
        </>}
        <Select value={platform} onValue={setPlatform} label="Platform" options={[['', 'All platforms'], ['ZOMATO', 'Zomato'], ['SWIGGY', 'Swiggy']]} />
      </div>
      <Loaded load={load}>{(all) => {
        const list = all.filter((o) => !platform || o.platform === platform)
        const good = list.filter((o) => !['REJECTED', 'CANCELLED', 'TIMED_OUT'].includes(o.state))
        return (
          <>
            <div class="row small muted">
              <span>{list.length} orders · {good.length} served · {money(good.reduce((s, o) => s + o.total, 0))}</span>
              {list.length >= 500 && <span class="bad-text">Showing the latest 500. Choose fewer days to see all.</span>}
            </div>
            <div class="card flush">
              {list.length === 0 ? <Empty>No online orders in these dates.</Empty> : (
                <div class="scroll"><table class="table">
                  <thead><tr><th>Received</th><th>Platform</th><th>Order</th><th>Status</th><th>Bill</th><th class="right">Total</th><th /></tr></thead>
                  <tbody>{list.map((o) => {
                    const [label, cls] = STATE[o.state] ?? [o.state, 'grey']
                    return (
                      <tr key={o.id}>
                        <td class="small">{dateTime(o.receivedAt)}</td>
                        <td>{PLATFORM[o.platform] ?? o.platform}</td>
                        <td><span class="mono small">{o.externalId}</span>{o.issue && <div class="small bad-text">{o.issue}</div>}</td>
                        <td><span class={'badge ' + cls}>{label}</span>{o.actedBy && <div class="small muted">{o.actedBy}</div>}</td>
                        <td class="small">{o.billLabel || (o.orderNo > 0 ? `Order #${o.orderNo}` : '—')}</td>
                        <td class="right num">{money(o.total)}</td>
                        <td class="right"><button class="btn ghost small" onClick={() => setOpen(o.id)}>Details</button></td>
                      </tr>
                    )
                  })}</tbody>
                </table></div>
              )}
            </div>
          </>
        )
      }}</Loaded>
      {open !== null && <Detail id={open} onClose={() => setOpen(null)} />}
    </div>
  )
}

// ---------------------------------------------------------------- one order: timeline, calls, raw

const EVENT: Record<string, string> = {
  RECEIVED: 'Received from platform', SEEN: 'Shown on a counter', ACCEPT: 'Accepted', REJECT: 'Rejected', READY: 'Marked ready',
  OWNER_ALERTED: 'Owner alerted (not answered in time)', TIMED_OUT: 'Timed out (nobody answered)', AUTO_ACCEPT_FAILED: 'Auto-accept failed',
  POS_CANCELLED: 'Cancelled at the counter (do-not-cook slip printed)', NEEDS_REVIEW: 'Needs checking', BILLED: 'Billed as paid online',
  BILL_FAILED: 'Could not bill', CALL_OK: 'Integrator confirmed', CALL_FAILED: 'Integrator call failed',
  UPDATE_ACCEPTED: 'Platform: accepted', UPDATE_READY: 'Platform: ready', UPDATE_DISPATCHED: 'Platform: picked up', UPDATE_COMPLETED: 'Platform: delivered',
  UPDATE_CANCELLED: 'Platform: cancelled', UPDATE_INFO: 'Platform update',
}

function Detail({ id, onClose }: { id: number; onClose: () => void }) {
  const ctx = useOutlet()
  const load = useLoad(() => api.get<OnlineDetail>(`${ctx.base}/online/orders/${id}`), [ctx.base, id])
  const [raw, setRaw] = useState(false)
  const pretty = (s: string) => { try { return JSON.stringify(JSON.parse(s), null, 2) } catch { return s } }
  return (
    <Drawer title="Online order" wide onClose={onClose} foot={<button class="btn" onClick={onClose}>Close</button>}>
      <Loaded load={load}>{(d) => {
        const o = d.order
        const [label, cls] = STATE[o.state] ?? [o.state, 'grey']
        return (
          <div class="stack">
            <div class="row"><b>{PLATFORM[o.platform] ?? o.platform} #{o.externalId}</b><span class="grow" /><span class={'badge ' + cls}>{label}</span></div>
            <div class="small muted">{dateTime(o.receivedAt)}{o.orderNo > 0 ? ` · Order #${o.orderNo}` : ''}{o.billLabel ? ` · Bill ${o.billLabel}` : ''}{o.paymentMode === 'COD' ? ' · Cash on delivery' : ''}</div>
            {o.issue && <div class="warn small">{o.issue}</div>}
            <table class="table small">
              <tbody>
                {o.items.map((i, n) => (
                  <tr key={n}><td>{i.qty} × {i.name}{i.options.length > 0 && <span class="muted"> ({i.options.map((x) => x.name).join(', ')})</span>}{i.note && <div class="muted">“{i.note}”</div>}</td>
                    <td class="right num">{money(i.unitPrice * i.qty)}</td></tr>
                ))}
                {o.packaging > 0 && <tr><td class="muted">Packaging</td><td class="right num">{money(o.packaging)}</td></tr>}
                {o.taxes > 0 && <tr><td class="muted">Taxes (platform)</td><td class="right num">{money(o.taxes)}</td></tr>}
                {o.discount > 0 && <tr><td class="muted">Restaurant discount</td><td class="right num">−{money(o.discount)}</td></tr>}
                {o.platformDiscount > 0 && <tr><td class="muted">Platform discount (not from you)</td><td class="right num">{money(o.platformDiscount)}</td></tr>}
                <tr><td><b>Total</b></td><td class="right num"><b>{money(o.total)}</b></td></tr>
              </tbody>
            </table>
            {o.note && <div class="small"><b>Customer note:</b> {o.note}</div>}
            {(o.customerName || o.riderName) && <div class="small muted">{o.customerName}{o.riderName ? ` · Rider ${o.riderName}` : ''}{o.riderStatus ? ` (${o.riderStatus.replace(/_/g, ' ')})` : ''}</div>}
            {o.cancelReason && <div class="small">Reason: {o.cancelReason}</div>}
            {isTestOrder(o) && ctx.canEdit && <TestUpdates id={o.id} state={o.state} reload={load.reload} />}

            <h3>Timeline</h3>
            {d.events.length === 0 ? <p class="muted small">No events.</p> : (
              <ul class="timeline small">
                {d.events.map((e, n) => (
                  <li key={n}><span class="mono muted">{time(e.at)}</span> <b>{EVENT[e.kind] ?? e.kind}</b>{e.actor && <span class="muted"> · {e.actor}</span>}{e.details && <div class="muted">{e.details}</div>}</li>
                ))}
              </ul>
            )}

            {d.calls.length > 0 && <>
              <h3>Calls to the integrator</h3>
              <CallTable calls={d.calls} reload={load.reload} />
            </>}

            <div><button class="link small" onClick={() => setRaw(!raw)}>{raw ? 'Hide' : 'Show'} exactly what the platform sent</button>
              <span class="small muted"> (useful for disputes with Zomato / Swiggy)</span></div>
            {raw && <>
              <pre class="raw">{pretty(d.raw)}</pre>
              <div><button class="btn ghost small" onClick={() => void navigator.clipboard?.writeText(d.raw).then(() => toast('Copied'), () => toast('Could not copy', 'bad'))}>Copy</button></div>
            </>}
          </div>
        )
      }}</Loaded>
    </Drawer>
  )
}

/** Test orders only: what the platform would say next. */
function TestUpdates({ id, state, reload }: { id: number; state: string; reload: () => void }) {
  const ctx = useOutlet()
  const a = useAction()
  if (['REJECTED', 'COMPLETED', 'CANCELLED', 'TIMED_OUT'].includes(state)) return null
  const say = (s: string, done: string) => a.run(async () => {
    await api.post(`${ctx.base}/online/orders/${id}/test-update`, { state: s })
    reload()
  }, done)
  return (
    <div class="card stack">
      <b class="small">Test order: play the platform</b>
      <div class="row" style={{ flexWrap: 'wrap' }}>
        {state === 'ACCEPTED' || state === 'READY' ? <>
          <button class="btn ghost small" disabled={a.busy} onClick={() => void say('DISPATCHED', 'Rider picked it up')}>Rider picked it up</button>
          <button class="btn ghost small" disabled={a.busy} onClick={() => void say('COMPLETED', 'Delivered')}>Delivered</button>
        </> : null}
        <button class="btn ghost small" disabled={a.busy} onClick={() => void say('CANCELLED', 'Cancelled by the customer')}>Customer cancelled</button>
      </div>
      <ErrorBox error={a.error} />
    </div>
  )
}

// ---------------------------------------------------------------- connection

function Connection() {
  const ctx = useOutlet()
  // "null" means not connected yet; wrapped so it still counts as loaded.
  const load = useLoad(async () => ({ ch: await api.get<ChannelRes | null>(`${ctx.base}/online/channel`) }), [ctx.base])
  return <Loaded load={load}>{({ ch }) => <ConnectionForm key={ch ? 'saved' : 'new'} ch={ch} reload={load.reload} />}</Loaded>
}

function ConnectionForm({ ch, reload }: { ch: ChannelRes | null; reload: () => void }) {
  const ctx = useOutlet()
  const owner = ctx.role === 'OWNER'
  const [provider, setProvider] = useState(ch?.provider ?? 'URBANPIPER')
  const [apiBase, setApiBase] = useState(ch?.apiBase ?? '')
  const [username, setUsername] = useState(ch?.username ?? '')
  const [secret, setSecret] = useState('')
  const [storeRef, setStoreRef] = useState(ch?.storeRef ?? '')
  const [enabled, setEnabled] = useState(ch?.enabled ?? true)
  const [autoAccept, setAutoAccept] = useState(ch?.autoAccept ?? false)
  const [autoSecs, setAutoSecs] = useState(String(ch?.autoAcceptSecs ?? 90))
  const [alertSecs, setAlertSecs] = useState(String(ch?.escalateSecs ?? 45))
  const [prep, setPrep] = useState(String(ch?.prepMinutes ?? 20))
  const [token, setToken] = useState<{ url: string; token: string } | null>(null)
  const a = useAction()
  const t = useAction()
  const [checked, setChecked] = useState<CheckRes | null>(null)
  const { testServer } = useServerInfo()
  const providers = testServer ? [...PROVIDERS, TEST_PROVIDER] : PROVIDERS
  const test = provider === 'TEST'

  const save = (rotate: boolean) => a.run(async () => {
    const n = (s: string) => Number.parseInt(s, 10)
    const r = await api.post<ChannelRes>(`${ctx.base}/online/channel`, {
      provider, apiBase: apiBase.trim(), username: username.trim(), secret: secret.trim() || null, storeRef: storeRef.trim(),
      autoAccept, autoAcceptSecs: n(autoSecs), escalateSecs: n(alertSecs), prepMinutes: n(prep), enabled, rotateWebhookToken: rotate,
    })
    setSecret('')
    if (r.webhookToken && r.provider !== 'TEST') setToken({ url: r.webhookUrl, token: r.webhookToken })
    reload()
  }, 'Saved')

  const rotate = async () => {
    if (!await confirmDialog('Make a new webhook token?', <p>The old token stops working at once. Orders will not arrive until you put the new token in your integrator account.</p>, 'Make new token')) return
    await save(true)
  }
  const check = () => t.run(async () => { const r = await api.post<CheckRes>(`${ctx.base}/online/check`); setChecked(r); reload() })
  const [label, cls] = STATUS[ch?.status ?? 'NEW'] ?? [ch?.status ?? '', 'grey']

  return (
    <div class="stack" style={{ maxWidth: 720 }}>
      {ch && <div class="card">
        <div class="row"><b>Status</b><span class={'badge ' + cls}>{label}</span><span class="grow" />
          <button class="btn ghost small" disabled={t.busy} onClick={() => void check()}>{t.busy ? 'Testing…' : 'Test connection'}</button></div>
        {ch.statusMsg && ch.status === 'FAILED' && <p class="small bad-text">{ch.statusMsg}</p>}
        {checked && <p class={'small ' + (checked.ok ? '' : 'bad-text')}>{checked.message}</p>}
        <ErrorBox error={t.error} />
        <p class="small muted">Last tested: {ch.checkedAt ? ago(ch.checkedAt) : 'never'} · Menu last sent: {ch.menuPushedAt ? ago(ch.menuPushedAt) : 'never'}</p>
      </div>}

      {!owner && <div class="warn small">Only the owner can change the connection.</div>}

      <div class="card stack">
        <h3>Integrator account</h3>
        <p class="small muted">Zomato and Swiggy send orders to a POS only through an approved integrator. Use the account your restaurant holds with the integrator and copy the details from its dashboard.</p>
        <Field label="Integrator"><Select value={provider} onValue={setProvider} options={providers} disabled={!owner} /></Field>
        {test ? <p class="small">No account needed. After connecting, open <b>Live orders</b> and send test orders. Nothing reaches the real Zomato or Swiggy.</p> : <>
        <Field label="Integrator address" hint="Starts with https://"><Input value={apiBase} onValue={setApiBase} placeholder="https://" disabled={!owner} maxLength={200} /></Field>
        <div class="grid2">
          <Field label="Username"><Input value={username} onValue={setUsername} disabled={!owner} maxLength={80} autoComplete="off" /></Field>
          <Field label="API key" hint={ch?.hasSecret ? 'Saved. Leave empty to keep it.' : 'Kept encrypted. Never shown again.'}>
            <Input type="password" value={secret} onValue={setSecret} disabled={!owner} maxLength={500} autoComplete="new-password" placeholder={ch?.hasSecret ? '••••••••' : ''} />
          </Field>
        </div>
        <Field label="Store ID at the integrator" hint="The ID of this outlet (location) in the integrator's dashboard."><Input value={storeRef} onValue={setStoreRef} disabled={!owner} maxLength={80} /></Field>
        </>}
      </div>

      <div class="card stack">
        <h3>Orders</h3>
        <div class="grid2">
          <Field label="Usual preparation time (minutes)" hint="Sent when an order is accepted. Counters can change it per order."><Input inputMode="numeric" value={prep} onValue={setPrep} disabled={!owner} /></Field>
          <Field label="Alert the owner after (seconds)" hint="SMS alert if a new order is not answered in this time."><Input inputMode="numeric" value={alertSecs} onValue={setAlertSecs} disabled={!owner} /></Field>
        </div>
        <Check checked={autoAccept} onChange={(v) => owner && setAutoAccept(v)}>Accept orders by themselves if nobody answers</Check>
        {autoAccept && <Field label="Auto-accept after (seconds)" hint="Platforms cancel unanswered orders after a few minutes. 90 seconds is safe."><Input inputMode="numeric" value={autoSecs} onValue={setAutoSecs} disabled={!owner} /></Field>}
        <p class="small muted">An order is only accepted while the day is open at the counter. If the day is closed, staff are alerted instead.</p>
        <Check checked={enabled} onChange={(v) => owner && setEnabled(v)}>Receive online orders</Check>
      </div>

      {ch && ch.provider !== 'TEST' && <div class="card stack">
        <h3>Webhook (orders coming in)</h3>
        <p class="small muted">Paste this address and token into your integrator account so it can send orders here.</p>
        <Field label="Webhook address"><Input value={ch.webhookUrl} onValue={() => undefined} class="mono" /></Field>
        <div class="row"><span class="small muted grow">The token is shown only once, when it is made.</span>
          {owner && <button class="btn ghost small" disabled={a.busy} onClick={() => void rotate()}>Make new token</button>}</div>
      </div>}

      <ErrorBox error={a.error} />
      {owner && <div class="row"><button class="btn" disabled={a.busy} onClick={() => void save(false)}>{ch ? 'Save changes' : 'Connect'}</button></div>}

      {token && (
        <Modal title="Webhook token" onClose={() => setToken(null)} foot={<button class="btn" onClick={() => setToken(null)}>I have copied it</button>}>
          <p>Put these in your integrator account. <b>The token is shown only now.</b> If it is lost, make a new one.</p>
          <Field label="Webhook address"><Input value={token.url} onValue={() => undefined} class="mono" /></Field>
          <Field label="Token"><Input value={token.token} onValue={() => undefined} class="mono" /></Field>
          <div><button class="btn ghost small" onClick={() => void navigator.clipboard?.writeText(token.token).then(() => toast('Token copied'), () => toast('Could not copy', 'bad'))}>Copy token</button></div>
        </Modal>
      )}
    </div>
  )
}

// ---------------------------------------------------------------- menu & items

function MenuPush() {
  const ctx = useOutlet()
  const ch = useLoad(() => api.get<ChannelRes | null>(`${ctx.base}/online/channel`), [ctx.base])
  const menu = useLoad(() => api.get<MenuAdmin>(`${ctx.base}/menu`), [ctx.base])
  useLive(ctx.live, ['menu'], menu.reload)
  const [q, setQ] = useState('')
  const a = useAction()
  const push = () => a.run(async () => {
    const r = await api.post<{ items: number }>(`${ctx.base}/online/menu-push`)
    toast(`Menu queued for ${r.items} platform${r.items === 1 ? '' : 's'}. It reaches Zomato and Swiggy in a minute or two.`)
    ch.reload()
  })
  const setAvailable = (id: string, name: string, available: boolean) =>
    act(() => api.post(`${ctx.base}/items/${id}/available`, { available }), available ? `${name} is available` : `${name} switched off on Zomato, Swiggy and the counter`).then(menu.reload)
  return (
    <div class="stack">
      <div class="card stack">
        <div class="row"><h3 class="grow">Send menu to Zomato & Swiggy</h3>
          {ctx.canEdit && <button class="btn" disabled={a.busy || !ch.data?.enabled} onClick={() => void push()}>Send menu now</button>}</div>
        <p class="small muted">Sends all items, sizes and add-ons with this outlet's Zomato and Swiggy prices. Send it again after you change prices or add items. Platforms may take some time to show changes.</p>
        {ch.data === null && <p class="small bad-text">Connect your integrator first.</p>}
        {ch.data && <p class="small muted">Last sent: {ch.data.menuPushedAt ? dateTime(ch.data.menuPushedAt) : 'never'}</p>}
        <ErrorBox error={a.error} />
      </div>
      <div class="card flush">
        <div class="row" style={{ padding: 12 }}><h3 class="grow">Items on / off</h3><Input value={q} onValue={setQ} placeholder="Search items" class="grow" /></div>
        <Loaded load={menu}>{(m) => {
          const s = q.trim().toLowerCase()
          const items = m.items.filter((i) => i.active && !i.hidden && (!s || i.name.toLowerCase().includes(s) || i.code.toLowerCase().includes(s)))
          const cat = new Map(m.categories.map((c) => [c.id, c.name]))
          const sized = new Set(m.variants.filter((v) => v.active).map((v) => v.itemId))
          return items.length === 0 ? <Empty>No items.</Empty> : (
            <div class="scroll"><table class="table">
              <thead><tr><th>Item</th><th>Category</th><th class="right">Zomato</th><th class="right">Swiggy</th><th>Available</th></tr></thead>
              <tbody>{items.map((i) => (
                <tr key={i.id}>
                  <td>{i.name} <span class="small muted mono">{i.code}</span></td>
                  <td class="small muted">{cat.get(i.categoryId) ?? ''}</td>
                  <td class="right num small">{sized.has(i.id) ? 'Sizes' : money(platformPrice(i, 'zomato'))}</td>
                  <td class="right num small">{sized.has(i.id) ? 'Sizes' : money(platformPrice(i, 'swiggy'))}</td>
                  <td>{ctx.canEdit ? <Check checked={i.available} onChange={(v) => void setAvailable(i.id, i.name, v)}>{i.available ? 'Yes' : 'Out'}</Check>
                    : <span class={'badge ' + (i.available ? 'ok' : 'bad')}>{i.available ? 'Yes' : 'Out'}</span>}</td>
                </tr>
              ))}</tbody>
            </table></div>
          )
        }}</Loaded>
      </div>
      <p class="small muted">Switching an item off also marks it out of stock at the counter, so it cannot be billed by mistake.</p>
    </div>
  )
}

/** The price sent to a platform: its own price, else delivery, else dine-in; this outlet's override first at each step. */
function platformPrice(i: ItemRow, p: 'zomato' | 'swiggy'): number {
  const pick = (k: keyof Prices) => i.priceOverride?.[k] ?? i.prices[k] ?? null
  return pick(p) ?? pick('delivery') ?? pick('dineIn') ?? 0
}

// ---------------------------------------------------------------- calls

const CALL: Record<string, string> = { ACCEPT: 'Accept', REJECT: 'Reject', READY: 'Food ready', MENU: 'Send menu', STORE: 'Store open / pause', ITEMS: 'Items on / off' }
const CALL_STATE: Record<string, [string, string]> = { PENDING: ['Waiting', 'run'], DONE: ['Done', 'ok'], FAILED: ['Failed', 'bad'], SENDING: ['Sending', 'run'] }

function Calls() {
  const ctx = useOutlet()
  const load = useLoad(() => api.get<AggCall[]>(`${ctx.base}/online/calls`), [ctx.base])
  useLive(ctx.live, ['online'], load.reload)
  return (
    <div class="stack">
      <p class="small muted">Every call DineX makes to your integrator in the last 7 days. Failed calls are tried again by themselves a few times; after that, fix the problem (often the API key) and press Retry.</p>
      <div class="card flush"><Loaded load={load}>{(c) => c.length === 0 ? <Empty>No calls yet.</Empty> : <CallTable calls={c} reload={load.reload} />}</Loaded></div>
    </div>
  )
}

function CallTable({ calls, reload }: { calls: AggCall[]; reload: () => void }) {
  const ctx = useOutlet()
  const retry = (c: AggCall) => act(() => api.post(`${ctx.base}/online/calls/${c.id}/retry`), 'Will try again now').then(reload)
  return (
    <div class="scroll"><table class="table small">
      <thead><tr><th>When</th><th>Call</th><th>Status</th><th>By</th><th /></tr></thead>
      <tbody>{calls.map((c) => {
        const [label, cls] = CALL_STATE[c.status] ?? [c.status, 'grey']
        return (
          <tr key={c.id}>
            <td>{dateTime(c.createdAt)}</td>
            <td>{CALL[c.action] ?? c.action}</td>
            <td><span class={'badge ' + cls}>{label}</span>{c.attempts > 1 && <span class="muted"> · {c.attempts} tries</span>}
              {c.lastError && c.status !== 'DONE' && <div class="bad-text">{c.lastError}</div>}</td>
            <td class="muted">{c.actor || '—'}</td>
            <td class="right">{c.status === 'FAILED' && ctx.canEdit && <button class="btn ghost small" onClick={() => void retry(c)}>Retry</button>}</td>
          </tr>
        )
      })}</tbody>
    </table></div>
  )
}
