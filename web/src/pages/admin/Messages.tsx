// Integrations → SMS & WhatsApp. The restaurant uses its own provider account: connections describe the provider's
// API once (with presets), message types say what goes out and on which channels, and the log shows every message with
// a resend. Sending is done by Tellex (queued with the bill, so a message never goes for a bill that was not made).

import { useState } from 'preact/hooks'
import { api, qs } from '../../api'
import { ago, dateTime } from '../../format'
import type { HttpProfile, MsgConnection, MsgEventCfg, MsgLogRow, MsgSetup, MsgTemplate } from '../../types'
import { act, Check, confirmDialog, Empty, ErrorBox, Field, Input, Loaded, Modal, PageHead, Select, Tabs, toast, useAction, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'

type Tab = 'events' | 'connections' | 'log' | 'inbound'
const CH: Record<string, string> = { SMS: 'SMS', WHATSAPP: 'WhatsApp', RCS: 'RCS' }
const CHANNELS = ['WHATSAPP', 'RCS', 'SMS']
const STATUS: Record<string, [string, string]> = {
  OK: ['Working', 'ok'], FAILED: ['Not working', 'bad'], NOT_SET: ['Not checked', 'run'],
}
const MSG_STATE: Record<string, [string, string]> = {
  PENDING: ['Waiting', 'run'], SENDING: ['Sending', 'run'], SENT: ['Sent', 'ok'], FAILED: ['Failed', 'bad'], EXPIRED: ['Too late', 'grey'], SKIPPED: ['Not sent', 'grey'],
}
const DELIVERY: Record<string, string> = { DELIVERED: 'Delivered', READ: 'Read', NOT_DELIVERED: 'Not delivered' }

export function MessagesPage() {
  const ctx = useOutlet()
  const [tab, setTab] = useState<Tab>('events')
  const load = useLoad(() => api.get<MsgSetup>(`${ctx.base}/messages/setup`), [ctx.base])
  return (
    <>
      <PageHead title="SMS & WhatsApp" sub="Messages to customers (bill, order ready, dues) and the day-end summary to you, sent from your own provider account." />
      <Tabs tabs={[['events', 'Messages'], ['connections', 'Connections'], ['log', 'Sent messages'], ['inbound', 'Replies & delivery']]} on={tab} set={setTab} />
      <Loaded load={load}>{(s) => (
        tab === 'events' ? <Events s={s} reload={load.reload} goConnect={() => setTab('connections')} />
          : tab === 'connections' ? <Connections s={s} reload={load.reload} />
          : tab === 'log' ? <Log />
          : <Inbound s={s} reload={load.reload} />
      )}</Loaded>
    </>
  )
}

// ---------------------------------------------------------------- message types and their wording

const SAMPLE: Record<string, string> = {
  customer: 'Asha', restaurant: 'Your restaurant', bill: 'A/24-25/0123', amount: '450.00', amount_inr: '₹450.00', date: '12 Dec 2026', time: '08:15 PM',
  link: 'https://…/b/7FkPq2…', link_id: '7FkPq2xYz…', order: '42', rider: 'Ramesh', rider_phone: '98xxxxxx10', due: '1,200.00', receipt: '17',
  balance: '850.00', sales: '48,250.00', bills: '96', cash: '12,400.00',
}
const preview = (text: string) => text.replace(/\{([a-zA-Z0-9_]+)\}/g, (m, k: string) => SAMPLE[k] ?? m)

function Events({ s, reload, goConnect }: { s: MsgSetup; reload: () => void; goConnect: () => void }) {
  const ctx = useOutlet()
  const [open, setOpen] = useState<string | null>(null)
  const working = s.connections.filter((c) => c.enabled)
  const counts = Object.fromEntries(s.last7Days.map((c) => [c.status, c.n]))
  return (
    <div class="stack">
      {working.length === 0 && <div class="warn">No connection is switched on yet. <button class="link" onClick={goConnect}>Set up SMS or WhatsApp</button> first.</div>}
      {s.last7Days.length > 0 && <p class="small muted">Last 7 days: {counts.SENT ?? 0} sent · {counts.PENDING ?? 0} waiting · {(counts.FAILED ?? 0) + (counts.EXPIRED ?? 0)} failed or too late</p>}
      <div class="card flush">
        <table class="table">
          <thead><tr><th>Message</th><th>Channels</th><th>Status</th><th /></tr></thead>
          <tbody>{s.events.map((e) => (
            <tr key={e.event}>
              <td><b>{e.label}</b>{e.toOwner && <span class="small muted"> (to you)</span>}<div class="small muted">{e.defaultText}</div></td>
              <td class="small">{e.enabled ? e.channels.map((c) => CH[c]).join(' → ') : '—'}{e.enabled && e.delayMinutes > 0 && <div class="muted">after {e.delayMinutes} min</div>}</td>
              <td>{e.enabled ? <span class="badge ok">On</span> : <span class="badge grey">Off</span>}</td>
              <td class="right">{ctx.canEdit && <button class="btn ghost small" onClick={() => setOpen(e.event)}>Edit</button>}</td>
            </tr>
          ))}</tbody>
        </table>
      </div>
      <p class="small muted">SMS in India needs each message registered on DLT with your sender ID. Write the message here exactly as registered, with {'{names}'} where DLT has {'{#var#}'}. Each name is cut to 30 characters in SMS.</p>
      {open && <EventEdit s={s} e={s.events.find((x) => x.event === open)!} onClose={() => setOpen(null)} onSaved={() => { setOpen(null); reload() }} />}
    </div>
  )
}

function EventEdit({ s, e, onClose, onSaved }: { s: MsgSetup; e: MsgEventCfg; onClose: () => void; onSaved: () => void }) {
  const ctx = useOutlet()
  const [enabled, setEnabled] = useState(e.enabled)
  const [channels, setChannels] = useState<string[]>(e.channels.length ? e.channels : ['SMS'])
  const [delay, setDelay] = useState(String(e.delayMinutes))
  const [toPhone, setToPhone] = useState(e.toPhone)
  const tpl = (c: string): MsgTemplate => s.templates.find((t) => t.event === e.event && t.channel === c) ?? { event: e.event, channel: c, templateId: '', text: '', params: '', language: 'en' }
  const [templates, setTemplates] = useState<Record<string, MsgTemplate>>(Object.fromEntries(CHANNELS.map((c) => [c, tpl(c)])))
  const a = useAction()
  const toggle = (c: string, on: boolean) => setChannels(on ? [...channels.filter((x) => x !== c), c] : channels.filter((x) => x !== c))
  const up = (i: number) => { if (i <= 0) return; const n = [...channels]; [n[i - 1], n[i]] = [n[i]!, n[i - 1]!]; setChannels(n) }
  const save = () => a.run(async () => {
    // wording first: the server refuses to switch on a channel without it
    for (const c of channels) {
      const t = templates[c]!
      const old = tpl(c)
      if (t.text !== old.text || t.templateId !== old.templateId || t.params !== old.params || t.language !== old.language)
        await api.post(`${ctx.base}/messages/template`, t)
    }
    const d = Number.parseInt(delay || '0', 10)
    await api.post(`${ctx.base}/messages/event`, { event: e.event, enabled, channels, delayMinutes: Number.isFinite(d) ? d : 0, toPhone })
    onSaved()
  }, 'Saved')
  return (
    <Modal title={e.label} wide onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button>
    </>}>
      <div class="stack">
        <Check checked={enabled} onChange={setEnabled}>Send this message</Check>
        {e.toOwner && <Field label="Your mobile number" hint="The day-end summary goes to this number."><Input value={toPhone} onValue={setToPhone} inputMode="tel" maxLength={16} /></Field>}
        <div>
          <div class="small muted" style={{ marginBottom: 4 }}>Channels, tried in this order (the next one is used if one fails or the customer has not agreed to it)</div>
          <div class="row" style={{ flexWrap: 'wrap', gap: 12 }}>
            {CHANNELS.map((c) => <Check key={c} checked={channels.includes(c)} onChange={(v) => toggle(c, v)}>{CH[c]}</Check>)}
          </div>
          {channels.length > 1 && <div class="row small" style={{ gap: 6, marginTop: 6 }}>
            {channels.map((c, i) => <span key={c} class="pill">{i + 1}. {CH[c]}{i > 0 && <button class="link" onClick={() => up(i)} aria-label={`Move ${CH[c]} up`}> ↑</button>}</span>)}
          </div>}
        </div>
        {!e.toOwner && <Field label="Send after (minutes)" hint={e.event === 'FEEDBACK' ? 'For example 60: an hour after the bill. Nothing is sent between 9 PM and 9 AM; it waits till morning.' : '0 = at once.'}>
          <Input value={delay} onValue={setDelay} inputMode="numeric" maxLength={4} />
        </Field>}
        {channels.map((c) => {
          const t = templates[c]!
          const set = (p: Partial<MsgTemplate>) => setTemplates({ ...templates, [c]: { ...t, ...p } })
          const conn = s.connections.find((x) => x.channel === c)
          return (
            <div key={c} class="card stack">
              <div class="row"><b class="grow">{CH[c]} message</b>{conn && !conn.enabled && <span class="badge run">{CH[c]} not switched on</span>}</div>
              <Field label="Message text" hint={c === 'SMS' ? 'Exactly as registered on DLT.' : 'For your reference and the log. The provider uses the approved template.'}>
                <textarea class="input" rows={3} maxLength={1000} value={t.text} onInput={(ev) => set({ text: ev.currentTarget.value })} />
              </Field>
              <div class="row small" style={{ flexWrap: 'wrap', gap: 4 }}>
                {e.vars.map((v) => <button key={v} class="pill" onClick={() => set({ text: t.text + `{${v}}` })}>{`{${v}}`}</button>)}
              </div>
              {t.text && <div class="small"><span class="muted">Preview: </span>{preview(t.text)}</div>}
              <div class="grid2">
                <Field label={c === 'SMS' ? 'DLT template ID' : 'Template name'}><Input value={t.templateId} onValue={(v) => set({ templateId: v })} maxLength={80} /></Field>
                {c !== 'SMS' && <Field label="Language code" hint="As approved, e.g. en, hi, en_US."><Input value={t.language} onValue={(v) => set({ language: v })} maxLength={10} /></Field>}
              </div>
              {c !== 'SMS' && <Field label="Template values, in order" hint={`Names sent as {var1}, {var2}… e.g. customer,bill,amount. You can use: ${e.vars.join(', ')}`}>
                <Input value={t.params} onValue={(v) => set({ params: v })} maxLength={300} />
              </Field>}
            </div>
          )
        })}
        {e.event === 'BILL_PAID' && <p class="small muted">Bill link: in WhatsApp use {'{link}'}. In SMS keep the address as fixed text in your DLT template and use {'{link_id}'} at its end, for example https://your-bill-address/b/{'{link_id}'}.</p>}
        <ErrorBox error={a.error} />
      </div>
    </Modal>
  )
}

// ---------------------------------------------------------------- connections

const BLANK: HttpProfile = { method: 'GET', url: '', headers: [], bodyType: 'NONE', body: '', phoneFormat: 'TEN_DIGIT', successContains: '', failureContains: '', messageIdField: '', balanceUrl: '', balanceField: '' }
const PRESETS: [string, string, HttpProfile][] = [
  ['sms-get', 'SMS: link (GET)', { ...BLANK, url: 'https://YOUR-PROVIDER.example/api/send?apikey={key}&sender={sender}&entityid={entity}&templateid={template}&mobile={to}&message={msg}' }],
  ['sms-json', 'SMS: JSON (POST)', { ...BLANK, method: 'POST', url: 'https://YOUR-PROVIDER.example/api/sms', headers: [{ name: 'Authorization', value: 'Bearer {key}' }], bodyType: 'JSON',
    body: '{"sender":"{sender}","to":"{to}","message":"{msg}","template_id":"{template}","entity_id":"{entity}"}' }],
  ['sms-form', 'SMS: form (POST)', { ...BLANK, method: 'POST', url: 'https://YOUR-PROVIDER.example/api/send', bodyType: 'FORM', body: 'apikey={key}&sender={sender}&numbers={to}&message={msg}' }],
  ['wa', 'WhatsApp template (Cloud API format)', { ...BLANK, method: 'POST', url: 'https://graph.facebook.com/v20.0/YOUR_PHONE_NUMBER_ID/messages',
    headers: [{ name: 'Authorization', value: 'Bearer {key}' }], bodyType: 'JSON', phoneFormat: 'WITH_91', messageIdField: 'messages.0.id',
    body: '{"messaging_product":"whatsapp","to":"{to}","type":"template","template":{"name":"{template}","language":{"code":"{lang}"},"components":[{"type":"body","parameters":[{"type":"text","text":"{var1}"},{"type":"text","text":"{var2}"},{"type":"text","text":"{var3}"}]}]}}' }],
]

function Connections({ s, reload }: { s: MsgSetup; reload: () => void }) {
  const ctx = useOutlet()
  const [edit, setEdit] = useState<MsgConnection | null>(null)
  const [check, setCheck] = useState<MsgConnection | null>(null)
  return (
    <div class="stack">
      <p class="small muted">Use your own SMS, WhatsApp or RCS provider. Describe its API once; the presets cover most Indian providers. Keys are kept encrypted and never shown again.</p>
      {s.connections.map((c) => {
        const [label, cls] = STATUS[c.status] ?? [c.status, 'grey']
        return (
          <div key={c.channel} class="card">
            <div class="row" style={{ flexWrap: 'wrap' }}>
              <b>{CH[c.channel]}</b>
              {c.enabled ? <span class={'badge ' + cls}>{label}</span> : <span class="badge grey">Off</span>}
              <span class="grow" />
              {ctx.canEdit && c.profile.url && <button class="btn ghost small" onClick={() => setCheck(c)}>Check connection</button>}
              {ctx.canEdit && <button class="btn ghost small" onClick={() => setEdit(c)}>{c.profile.url ? 'Edit' : 'Set up'}</button>}
            </div>
            {c.profile.url && <div class="small muted">{host(c.profile.url)}{c.senderId ? ` · Sender ${c.senderId}` : ''}{c.requireOptIn ? ' · Only customers who agreed' : ''}
              {c.balanceText ? ` · Balance ${c.balanceText}` : ''}{c.checkedAt ? ` · Checked ${ago(c.checkedAt)}` : ''}</div>}
            {c.statusMsg && c.status !== 'OK' && <div class={'small ' + (c.status === 'FAILED' ? 'bad-text' : 'muted')}>{c.statusMsg}</div>}
          </div>
        )
      })}
      {edit && <ConnectionEdit c={edit} onClose={() => setEdit(null)} onSaved={() => { setEdit(null); reload() }} />}
      {check && <CheckModal s={s} c={check} onClose={() => { setCheck(null); reload() }} />}
    </div>
  )
}

const host = (u: string) => { try { return new URL(u.replace(/\{[^}]*\}/g, 'x')).host } catch { return u.slice(0, 40) } }

function ConnectionEdit({ c, onClose, onSaved }: { c: MsgConnection; onClose: () => void; onSaved: () => void }) {
  const ctx = useOutlet()
  const [p, setP] = useState<HttpProfile>(c.profile.url ? c.profile : { ...BLANK, ...(c.channel === 'WHATSAPP' ? PRESETS[3]![2] : PRESETS[0]![2]) })
  const [enabled, setEnabled] = useState(c.enabled || !c.profile.url)
  const [key, setKey] = useState('')
  const [user, setUser] = useState(c.userName)
  const [sender, setSender] = useState(c.senderId)
  const [entity, setEntity] = useState(c.entityId)
  const [optIn, setOptIn] = useState(c.profile.url ? c.requireOptIn : c.channel !== 'SMS')
  const [advanced, setAdvanced] = useState(false)
  const a = useAction()
  const set = (x: Partial<HttpProfile>) => setP({ ...p, ...x })
  const save = () => a.run(async () => {
    await api.post(`${ctx.base}/messages/connection`, { channel: c.channel, enabled, profile: p, newKey: key.trim() || null, userName: user, senderId: sender, entityId: entity, requireOptIn: optIn })
    onSaved()
  }, 'Saved. Now press Check connection.')
  return (
    <Modal title={`${CH[c.channel]} connection`} wide onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button>
    </>}>
      <div class="stack">
        <div class="row small" style={{ flexWrap: 'wrap', gap: 6 }}><span class="muted">Start from:</span>
          {PRESETS.map(([k, label, preset]) => <button key={k} class="pill" onClick={() => setP({ ...preset })}>{label}</button>)}
        </div>
        <div class="grid2">
          <Field label="Method"><Select value={p.method} onValue={(v) => set({ method: v, bodyType: v === 'GET' ? 'NONE' : p.bodyType === 'NONE' ? 'JSON' : p.bodyType })} options={[['GET', 'GET (link)'], ['POST', 'POST']]} /></Field>
          <Field label="Mobile number as"><Select value={p.phoneFormat} onValue={(v) => set({ phoneFormat: v })} options={[['TEN_DIGIT', '98xxxxxxxx'], ['WITH_91', '9198xxxxxxxx'], ['PLUS_91', '+9198xxxxxxxx']]} /></Field>
        </div>
        <Field label="Send address" hint="From your provider's API page. Use {key} {to} {msg} {sender} {entity} {template} {lang} {var1}…{var10}; the server name must be fixed text.">
          <textarea class="input mono" rows={2} value={p.url} onInput={(e) => set({ url: e.currentTarget.value.trim() })} maxLength={2000} />
        </Field>
        {p.method === 'POST' && <>
          <Field label="Body type"><Select value={p.bodyType} onValue={(v) => set({ bodyType: v })} options={[['JSON', 'JSON'], ['FORM', 'Form'], ['TEXT', 'Text']]} /></Field>
          <Field label="Body"><textarea class="input mono" rows={4} value={p.body} onInput={(e) => set({ body: e.currentTarget.value })} maxLength={8000} /></Field>
        </>}
        <div>
          <div class="row"><span class="small muted grow">Headers</span><button class="link small" onClick={() => set({ headers: [...p.headers, { name: '', value: '' }] })}>+ Add header</button></div>
          {p.headers.map((h, i) => (
            <div key={i} class="row" style={{ gap: 6, marginTop: 4 }}>
              <Input value={h.name} onValue={(v) => set({ headers: p.headers.map((x, j) => j === i ? { ...x, name: v } : x) })} placeholder="Name" maxLength={64} />
              <Input value={h.value} onValue={(v) => set({ headers: p.headers.map((x, j) => j === i ? { ...x, value: v } : x) })} placeholder="Value, e.g. Bearer {key}" maxLength={500} />
              <button class="btn ghost small" aria-label="Remove header" onClick={() => set({ headers: p.headers.filter((_, j) => j !== i) })}>×</button>
            </div>
          ))}
        </div>
        <div class="grid2">
          <Field label="API key" hint={c.hasKey ? 'Saved. Leave empty to keep it.' : 'Kept encrypted.'}>
            <Input type="password" value={key} onValue={setKey} autoComplete="new-password" placeholder={c.hasKey ? '••••••••' : ''} maxLength={500} />
          </Field>
          <Field label="Username (if the provider needs one)"><Input value={user} onValue={setUser} maxLength={60} autoComplete="off" /></Field>
          {c.channel === 'SMS' && <>
            <Field label="Sender ID" hint="6 letters, as on DLT."><Input value={sender} onValue={(v) => setSender(v.toUpperCase())} maxLength={11} /></Field>
            <Field label="DLT entity ID"><Input value={entity} onValue={setEntity} inputMode="numeric" maxLength={30} /></Field>
          </>}
        </div>
        <button class="link small" style={{ alignSelf: 'flex-start' }} onClick={() => setAdvanced(!advanced)}>{advanced ? 'Hide' : 'Show'} reply checks and balance</button>
        {advanced && <div class="grid2">
          <Field label="Reply must contain (optional)" hint="e.g. success"><Input value={p.successContains} onValue={(v) => set({ successContains: v })} maxLength={60} /></Field>
          <Field label="Reply means failed if it contains" hint="e.g. error"><Input value={p.failureContains} onValue={(v) => set({ failureContains: v })} maxLength={60} /></Field>
          <Field label="Message ID in the reply" hint="e.g. data.id. Needed for delivery reports."><Input value={p.messageIdField} onValue={(v) => set({ messageIdField: v })} maxLength={60} /></Field>
          <Field label="Balance address (optional)" hint="Checking with it costs no message."><Input value={p.balanceUrl} onValue={(v) => set({ balanceUrl: v.trim() })} maxLength={2000} /></Field>
          <Field label="Balance in the reply" hint="e.g. balance"><Input value={p.balanceField} onValue={(v) => set({ balanceField: v })} maxLength={60} /></Field>
        </div>}
        <Check checked={optIn} onChange={setOptIn}>Only to customers who agreed to messages{c.channel !== 'SMS' ? ' (WhatsApp and RCS rules need this)' : ''}</Check>
        <Check checked={enabled} onChange={setEnabled}>Switched on</Check>
        <ErrorBox error={a.error} />
      </div>
    </Modal>
  )
}

function CheckModal({ s, c, onClose }: { s: MsgSetup; c: MsgConnection; onClose: () => void }) {
  const ctx = useOutlet()
  const [to, setTo] = useState('')
  const [event, setEvent] = useState(s.templates.find((t) => t.channel === c.channel)?.event ?? 'BILL_PAID')
  const [res, setRes] = useState<{ ok: boolean; message: string } | null>(null)
  const a = useAction()
  const go = () => a.run(async () => setRes(await api.post<{ ok: boolean; message: string }>(`${ctx.base}/messages/check`, { channel: c.channel, testTo: to, event })))
  return (
    <Modal title={`Check ${CH[c.channel]} connection`} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Close</button>
      <button class="btn" disabled={a.busy} onClick={() => void go()}>{a.busy ? 'Checking…' : 'Check now'}</button>
    </>}>
      <div class="stack">
        {c.profile.balanceUrl ? <p class="small muted">Tellex asks the provider for your balance. No message is sent.</p> : <>
          <p class="small muted">A real message is sent to this number, using the wording of the message type below (providers block free text).</p>
          <Field label="Your mobile number"><Input value={to} onValue={setTo} inputMode="tel" maxLength={16} autoFocus /></Field>
          <Field label="Message to send"><Select value={event} onValue={setEvent} options={s.events.map((e) => [e.event, e.label] as [string, string])} /></Field>
        </>}
        {res && <div class={res.ok ? 'okmsg' : 'err'}>{res.message}</div>}
        <ErrorBox error={a.error} />
      </div>
    </Modal>
  )
}

// ---------------------------------------------------------------- log

function Log() {
  const ctx = useOutlet()
  const [status, setStatus] = useState('')
  const [rows, setRows] = useState<MsgLogRow[]>([])
  const [more, setMore] = useState(true)
  const load = useLoad(async () => {
    const r = await api.get<MsgLogRow[]>(`${ctx.base}/messages/log${qs({ status })}`)
    setRows(r); setMore(r.length >= 200); return r
  }, [ctx.base, status])
  const next = () => act(async () => {
    const last = rows[rows.length - 1]
    if (!last) return
    const r = await api.get<MsgLogRow[]>(`${ctx.base}/messages/log${qs({ status, before: last.id })}`)
    setRows([...rows, ...r]); setMore(r.length >= 200)
  })
  const resend = (m: MsgLogRow) => act(() => api.post(`${ctx.base}/messages/${m.id}/resend`), 'Will be sent again').then(load.reload)
  const label = (e: string) => ({ BILL_PAID: 'Bill', ORDER_READY: 'Order ready', OUT_FOR_DELIVERY: 'Out for delivery', CREDIT_BILL: 'Credit bill', DUES_RECEIVED: 'Dues received',
    WALLET_TOPUP: 'Wallet top-up', FEEDBACK: 'Feedback', DAY_CLOSED: 'Day-end summary' } as Record<string, string>)[e] ?? e
  return (
    <div class="stack">
      <div class="row"><Select value={status} onValue={setStatus} label="Status" options={[['', 'All'], ['SENT', 'Sent'], ['PENDING', 'Waiting'], ['FAILED', 'Failed'], ['EXPIRED', 'Too late'], ['SKIPPED', 'Not sent']]} /></div>
      <Loaded load={load}>{() => rows.length === 0 ? <Empty>No messages yet.</Empty> : (
        <div class="card flush"><div class="scroll"><table class="table small">
          <thead><tr><th>When</th><th>Message</th><th>To</th><th>Status</th><th /></tr></thead>
          <tbody>{rows.map((m) => {
            const [l, cls] = MSG_STATE[m.status] ?? [m.status, 'grey']
            return (
              <tr key={m.id}>
                <td>{dateTime(m.createdAt)}</td>
                <td><b>{label(m.event)}</b>{m.channel && <span class="muted"> · {CH[m.channel] ?? m.channel}</span>}{m.text && <div class="muted" style={{ maxWidth: 360 }}>{m.text}</div>}</td>
                <td class="mono">{m.to}</td>
                <td><span class={'badge ' + cls}>{l}</span>{m.delivery && <div>{DELIVERY[m.delivery] ?? m.delivery}</div>}
                  {m.lastError && m.status !== 'SENT' && <div class={m.status === 'PENDING' ? 'muted' : 'bad-text'}>{m.lastError}</div>}</td>
                <td class="right">{ctx.canEdit && ['FAILED', 'EXPIRED', 'SKIPPED'].includes(m.status) && <button class="btn ghost small" onClick={() => void resend(m)}>Send again</button>}</td>
              </tr>
            )
          })}</tbody>
        </table></div></div>
      )}</Loaded>
      {more && <div><button class="btn ghost" onClick={() => void next()}>Show older</button></div>}
      <p class="small muted">Messages are kept for 90 days. Numbers are partly hidden.</p>
    </div>
  )
}

// ---------------------------------------------------------------- replies and delivery reports

function Inbound({ s, reload }: { s: MsgSetup; reload: () => void }) {
  const ctx = useOutlet()
  const [shown, setShown] = useState<{ deliveryUrl: string; stopUrl: string } | null>(null)
  const make = async () => {
    if (s.inboundReady && !await confirmDialog('Make new addresses?', <p>The old addresses stop working at once. Put the new ones in your provider account.</p>, 'Make new')) return
    const r = await act(() => api.post<{ deliveryUrl: string; stopUrl: string; token: string }>(`${ctx.base}/messages/inbound-token`))
    if (r) { setShown(r); reload() }
  }
  const copy = (t: string) => void navigator.clipboard?.writeText(t).then(() => toast('Copied'), () => toast('Could not copy', 'bad'))
  return (
    <div class="stack" style={{ maxWidth: 720 }}>
      <div class="card stack">
        <h3>Delivery reports and STOP replies</h3>
        <p class="small muted">Give these two addresses to your provider (often called "DLR callback" and "inbound / MO webhook"). Then the log shows which messages were delivered, and a customer who replies STOP gets no more messages from any of your outlets. START lets them back in.</p>
        {s.inboundReady ? <p class="small"><span class="badge ok">Set up</span> The addresses contain a secret and are shown only when made.</p> : <p class="small muted">Not set up yet.</p>}
        {ctx.canEdit && <div><button class="btn" onClick={() => void make()}>{s.inboundReady ? 'Make new addresses' : 'Make addresses'}</button></div>}
      </div>
      {shown && (
        <Modal title="Addresses for your provider" onClose={() => setShown(null)} foot={<button class="btn" onClick={() => setShown(null)}>I have copied them</button>}>
          <p><b>Shown only now.</b> If they are lost, make new ones.</p>
          <Field label="Delivery reports (GET or POST)"><Input value={shown.deliveryUrl} onValue={() => undefined} class="mono" /></Field>
          <div><button class="btn ghost small" onClick={() => copy(shown.deliveryUrl)}>Copy</button></div>
          <Field label="Customer replies (STOP / START)"><Input value={shown.stopUrl} onValue={() => undefined} class="mono" /></Field>
          <div><button class="btn ghost small" onClick={() => copy(shown.stopUrl)}>Copy</button></div>
        </Modal>
      )}
    </div>
  )
}
