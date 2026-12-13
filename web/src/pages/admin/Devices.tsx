// Devices of this outlet: add one with a one-time code (QR), rename, remove.

import { useEffect, useState } from 'preact/hooks'
import { api } from '../../api'
import { BRAND } from '../../brand'
import { ago } from '../../format'
import type { DeviceCode, DeviceRow } from '../../types'
import { act, confirmDialog, Empty, ErrorBox, Field, Input, Loaded, Modal, PageHead, Qr, useAction, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'

const KINDS: [string, string, string][] = [
  ['COUNTER', 'Counter (Android)', 'Billing on an Android tablet or phone. Also prints to network and Bluetooth printers, and keeps billing when the internet drops.'],
  ['WAITER', 'Waiter phone', 'Android phone for taking orders at the table.'],
  ['POS_WEB', 'Browser counter', 'Billing in a web browser on a computer at the counter.'],
  ['KITCHEN', 'Kitchen screen', 'Shows KOTs in the kitchen on any TV, tablet or computer browser.'],
  ['DISPLAY', 'Order-ready display', 'Shows customers which orders are being prepared and ready.'],
  ['PRINTER', 'Print helper (Windows)', 'Small Windows program that prints to USB and Windows printers.'],
]
const BROWSER = new Set(['KITCHEN', 'DISPLAY', 'POS_WEB'])
export const kindLabel = (k: string) => KINDS.find(([v]) => v === k)?.[1] ?? (k === 'MAIN' ? 'Main tablet (old)' : k)

export function DevicesPage() {
  const ctx = useOutlet()
  const load = useLoad(() => api.get<DeviceRow[]>(`${ctx.base}/registered-devices`), [ctx.base])
  const [adding, setAdding] = useState(false)
  const [renaming, setRenaming] = useState<DeviceRow | null>(null)

  const remove = async (d: DeviceRow) => {
    if (!await confirmDialog(`Remove ${d.label} ${d.name}?`, <p>It stops working at once and anyone signed in on it is signed out. To use it again, add it again with a new code.</p>, 'Remove')) return
    await act(() => api.del(`${ctx.base}/registered-devices/${d.id}`), 'Device removed')
    load.reload()
  }

  return (
    <>
      <PageHead title="Devices" sub="Counters, waiter phones, kitchen screens and print helpers of this outlet.">
        {ctx.canEdit && <button class="btn" onClick={() => setAdding(true)}>Add device</button>}
      </PageHead>
      <Loaded load={load}>{(list) => {
        const active = list.filter((d) => d.active)
        return (
          <div class="card flush">
            {active.length === 0 ? <Empty>No devices yet. Add the counter first.</Empty> : (
              <div class="scroll"><table class="table">
                <thead><tr><th>Device</th><th>Type</th><th>App</th><th>Last seen</th><th /></tr></thead>
                <tbody>{active.map((d) => (
                  <tr key={d.id}>
                    <td><b>{d.label}</b> {d.name}
                      {d.pendingOffline > 0 && <div><span class="badge run">{d.pendingOffline} bills not uploaded yet</span></div>}</td>
                    <td>{kindLabel(d.kind)}</td>
                    <td class="small muted">{[d.platform, d.appVersion].filter(Boolean).join(' ') || '—'}</td>
                    <td class="small">{ago(d.lastSeen)}</td>
                    <td class="right">{ctx.canEdit && <div class="row" style={{ justifyContent: 'flex-end' }}>
                      <button class="btn ghost small" onClick={() => setRenaming(d)}>Rename</button>
                      <button class="btn danger ghost small" onClick={() => void remove(d)}>Remove</button>
                    </div>}</td>
                  </tr>
                ))}</tbody>
              </table></div>
            )}
          </div>
        )
      }}</Loaded>
      {adding && <AddDevice onClose={() => { setAdding(false); load.reload() }} />}
      {renaming && <Rename d={renaming} onClose={() => setRenaming(null)} onSaved={() => { setRenaming(null); load.reload() }} />}
    </>
  )
}

function AddDevice({ onClose }: { onClose: () => void }) {
  const ctx = useOutlet()
  const [kind, setKind] = useState('COUNTER')
  const [name, setName] = useState('')
  const [code, setCode] = useState<DeviceCode | null>(null)
  const [now, setNow] = useState(Date.now())
  const a = useAction()

  useEffect(() => {
    if (!code) return
    const t = window.setInterval(() => setNow(Date.now()), 1000)
    return () => window.clearInterval(t)
  }, [code])

  const make = () => a.run(async () => {
    setCode(await api.post<DeviceCode>(`${ctx.base}/device-codes`, { kind, name: name.trim() }))
    setNow(Date.now())
  })

  if (code) {
    const left = Math.max(0, Math.floor((code.expiresAt - now) / 1000))
    const browser = BROWSER.has(code.kind)
    return (
      <Modal title={`Add ${kindLabel(code.kind).toLowerCase()}`} onClose={onClose} foot={<button class="btn" onClick={onClose}>Done</button>}>
        {left > 0 ? (
          <>
            <ol class="steps">
              {browser ? (
                <li><span>On the {code.kind === 'POS_WEB' ? 'counter computer' : 'screen'}, open this link or scan the QR.<br />
                  <a href={code.webLink} target="_blank" rel="noopener noreferrer" class="mono small">{code.webLink}</a></span></li>
              ) : code.kind === 'PRINTER' ? (
                <li><span>Open the {BRAND.product} print helper on the computer.</span></li>
              ) : (
                <li><span>Open the {BRAND.product} app on the device and tap <b>Register this device</b>.</span></li>
              )}
              <li><span>{browser ? 'The browser sets itself up.' : 'Scan the QR below, or type the code.'}</span></li>
              <li><span>The device appears in your list. This code works once.</span></li>
            </ol>
            <Qr text={browser ? code.webLink : code.appLink} label="Registration code" />
            <div class="bigcode" data-testid="device-code">{code.code}</div>
            <p class="muted small" style={{ textAlign: 'center' }}>Works once. Ends in {Math.floor(left / 60)}:{String(left % 60).padStart(2, '0')}.</p>
          </>
        ) : (
          <div class="warn">This code has ended. <button class="link" onClick={() => setCode(null)}>Make a new one</button></div>
        )}
      </Modal>
    )
  }

  return (
    <Modal title="Add device" onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy} onClick={() => void make()}>Get code</button>
    </>}>
      <div class="stack">
        {KINDS.map(([k, label, hint]) => (
          <label key={k} class="check" style={{ alignItems: 'flex-start' }}>
            <input type="radio" name="kind" checked={kind === k} onChange={() => setKind(k)} />
            <span><b>{label}</b><br /><span class="small muted">{hint}</span></span>
          </label>
        ))}
      </div>
      <Field label="Name (optional)" hint="For example: Front counter, Raju's phone, Tandoor screen."><Input value={name} onValue={setName} maxLength={40} /></Field>
      <ErrorBox error={a.error} />
    </Modal>
  )
}

function Rename({ d, onClose, onSaved }: { d: DeviceRow; onClose: () => void; onSaved: () => void }) {
  const ctx = useOutlet()
  const [name, setName] = useState(d.name)
  const a = useAction()
  const save = () => a.run(async () => { await api.post(`${ctx.base}/registered-devices/${d.id}/name`, { name: name.trim() }); onSaved() }, 'Saved')
  return (
    <Modal title={`Rename ${d.label}`} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy || !name.trim()} onClick={() => void save()}>Save</button>
    </>}>
      <Field label="Name"><Input value={name} onValue={setName} maxLength={40} autoFocus onEnter={() => void save()} /></Field>
      <ErrorBox error={a.error} />
    </Modal>
  )
}
