// Kitchens & printers: kitchen sections (shared), where each section's KOTs print at this outlet, the outlet's
// printers and the device that prints for each, and print jobs that need attention.

import { useState } from 'preact/hooks'
import { api } from '../../api'
import { ago, dateTime } from '../../format'
import { useLive } from '../../live'
import type { DeviceRow, JobStatus, KitchenRow, MenuAdmin, PrinterRow } from '../../types'
import { act, Check, confirmDialog, Empty, ErrorBox, Field, Input, Invalid, Loaded, Modal, PageHead, Select, toast, useAction, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'

type Data = { menu: MenuAdmin; printers: PrinterRow[]; devices: DeviceRow[] }

const CONN: [string, string][] = [['NETWORK', 'Network (LAN / Wi-Fi, IP address)'], ['BLUETOOTH', 'Bluetooth'], ['WINDOWS', 'Installed on a Windows computer (USB etc.)']]
const connLabel = (c: string) => ({ NETWORK: 'Network', BLUETOOTH: 'Bluetooth', WINDOWS: 'Windows computer' } as Record<string, string>)[c] ?? c
/** Which registered devices can print for a printer connected this way. */
const stationKinds = (conn: string) => (conn === 'WINDOWS' ? ['PRINTER'] : ['COUNTER', 'MAIN'])

export function KitchensPage() {
  const ctx = useOutlet()
  const load = useLoad(async (): Promise<Data> => {
    const [menu, printers, devices] = await Promise.all([
      api.get<MenuAdmin>(`${ctx.base}/menu`), api.get<PrinterRow[]>(`${ctx.base}/printers`), api.get<DeviceRow[]>(`${ctx.base}/registered-devices`),
    ])
    return { menu, printers, devices }
  }, [ctx.base])
  useLive(ctx.live, ['menu', 'print'], load.reload)
  return (
    <>
      <PageHead title="Kitchens & printers" sub="Where KOTs and bills print at this outlet." />
      <Loaded load={load}>
        {(d) => (
          <div class="stack">
            <Problems />
            <Printers d={d} reload={load.reload} />
            <Kitchens d={d} reload={load.reload} />
          </div>
        )}
      </Loaded>
    </>
  )
}

// ---------------------------------------------------------------- print problems

function Problems() {
  const ctx = useOutlet()
  const load = useLoad(() => api.get<JobStatus[]>(`${ctx.base}/print-problems`), [ctx.base])
  useLive(ctx.live, ['print'], load.reload)
  const [all, setAll] = useState(false)
  const jobs = load.data ?? []
  if (!jobs.length) return load.error ? <ErrorBox error={load.error} /> : null
  const retry = (j: JobStatus) => act(() => api.post(`${ctx.base}/print/${j.id}/retry`), 'Sent to the printer again').then(load.reload)
  return (
    <div class="card flush">
      <div class="card-head"><h2 class="grow">Print problems</h2><span class="badge bad">{jobs.length}</span></div>
      <table class="table">
        <thead><tr><th>What</th><th>Printer</th><th>Problem</th><th>When</th><th /></tr></thead>
        <tbody>
          {(all ? jobs : jobs.slice(0, 8)).map((j) => (
            <tr key={j.id}>
              <td>{j.title}</td>
              <td>{j.printer || <span class="muted">none</span>}</td>
              <td>
                {j.status === 'FAILED' ? <span class="badge bad">Failed</span> : j.status === 'NO_PRINTER' ? <span class="badge bad">No printer</span> : <span class="badge run">Not picked up</span>}
                <div class="small muted">{j.error || (j.late ? 'The print device seems to be off or offline.' : '')}</div>
              </td>
              <td class="small">{dateTime(j.createdAt)}</td>
              <td class="right">{ctx.canEdit && <button class="btn small ghost" onClick={() => void retry(j)}>Retry</button>}</td>
            </tr>
          ))}
        </tbody>
      </table>
      {jobs.length > 8 && <div class="card-foot"><button class="link" onClick={() => setAll(!all)}>{all ? 'Show fewer' : `Show all ${jobs.length}`}</button></div>}
    </div>
  )
}

// ---------------------------------------------------------------- printers

function Printers({ d, reload }: { d: Data; reload: () => void }) {
  const ctx = useOutlet()
  const [edit, setEdit] = useState<PrinterRow | 'new' | null>(null)
  const test = (p: PrinterRow) => act(() => api.post(`${ctx.base}/printers/${p.id}/test`), `Test page sent to ${p.name}`)
  return (
    <div class="card flush">
      <div class="card-head">
        <div class="grow"><h2>Printers</h2><span class="small muted">Each printer is printed by one device at this outlet: an Android counter, or the DineX print helper on a Windows computer.</span></div>
        {ctx.canEdit && <button class="btn" onClick={() => setEdit('new')}>Add printer</button>}
      </div>
      {d.printers.length === 0 ? <Empty>No printers yet. Without a printer, KOTs still show on kitchen screens.</Empty> : (
        <table class="table">
          <thead><tr><th>Name</th><th>Connection</th><th>Paper</th><th>Printed by</th><th /><th /></tr></thead>
          <tbody>
            {d.printers.map((p) => {
              const station = d.devices.find((x) => x.id === p.stationDeviceId)
              return (
                <tr key={p.id} class={(ctx.canEdit ? 'click ' : '') + (p.active ? '' : 'off')} onClick={() => ctx.canEdit && setEdit(p)}>
                  <td><b>{p.name}</b> {p.isBillPrinter && <span class="badge">Bills</span>}</td>
                  <td>{connLabel(p.connection)}<div class="small muted mono">{p.address}{p.connection === 'NETWORK' ? ':' + p.port : ''}</div></td>
                  <td>{p.paperMm} mm</td>
                  <td>
                    {p.stationDeviceId ? <>{p.stationName || station?.name || 'Device'}{station && <div class="small muted">seen {ago(station.lastSeen)}</div>}</>
                      : <span class="badge bad">No device chosen</span>}
                  </td>
                  <td>{!p.active && <span class="badge bad">Off</span>}</td>
                  <td class="right" onClick={(e) => e.stopPropagation()}>
                    {ctx.canEdit && p.active && <button class="btn small ghost" onClick={() => void test(p)}>Test print</button>}
                  </td>
                </tr>
              )
            })}
          </tbody>
        </table>
      )}
      {edit && <PrinterForm d={d} p={edit === 'new' ? undefined : edit} onClose={() => setEdit(null)} onSaved={() => { setEdit(null); reload() }} />}
    </div>
  )
}

function PrinterForm({ d, p, onClose, onSaved }: { d: Data; p?: PrinterRow; onClose: () => void; onSaved: () => void }) {
  const ctx = useOutlet()
  const [name, setName] = useState(p?.name ?? (d.printers.length === 0 ? 'Counter' : ''))
  const [conn, setConn] = useState(p?.connection ?? 'NETWORK')
  const [address, setAddress] = useState(p?.address ?? '')
  const [port, setPort] = useState(String(p?.port ?? 9100))
  const [paper, setPaper] = useState(String(p?.paperMm ?? 80))
  const [station, setStation] = useState(p?.stationDeviceId ?? '')
  const [bill, setBill] = useState(p?.isBillPrinter ?? d.printers.length === 0)
  const [active, setActive] = useState(p?.active ?? true)
  const a = useAction()

  const kinds = stationKinds(conn)
  const stations = d.devices.filter((x) => x.active && kinds.includes(x.kind))
  const stationOk = !station || stations.some((x) => x.id === station)
  const helperPrinters = conn === 'WINDOWS' ? (stations.find((x) => x.id === station)?.printers ?? []) : []

  const save = () => a.run(async () => {
    const n = Number(port)
    if (conn === 'NETWORK' && (!Number.isInteger(n) || n < 1 || n > 65535)) throw new Invalid('Port must be 1–65535 (usually 9100).', 'पोर्ट 1–65535 हो (आमतौर पर 9100)।')
    if (!stationOk) throw new Invalid('Choose a device that can print this printer.', 'ऐसा डिवाइस चुनें जो यह प्रिंटर चला सके।')
    if (p?.active && !active && !(await confirmDialog(`Switch off ${p.name}?`, <p class="muted">Kitchens that print here will print on the bill printer instead.</p>, 'Switch off'))) return
    await api.post(`${ctx.base}/printers`, {
      id: p?.id ?? null, name: name.trim(), connection: conn, address: address.trim(), port: conn === 'NETWORK' ? n : 9100,
      paperMm: Number(paper), stationDeviceId: station || null, isBillPrinter: bill, active,
    })
    toast(p ? 'Printer saved' : 'Printer added')
    onSaved()
  })

  return (
    <Modal title={p ? `Printer: ${p.name}` : 'New printer'} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button><button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button>
    </>}>
      <div class="grid2">
        <Field label="Name" hint="For example Counter, Kitchen, Bar"><Input value={name} onValue={setName} maxLength={30} autoFocus /></Field>
        <Field label="Paper width"><Select value={paper} onValue={setPaper} options={[['80', '80 mm (3 inch)'], ['58', '58 mm (2 inch)']]} /></Field>
      </div>
      <Field label="How is it connected?"><Select value={conn} onValue={(v) => { setConn(v); setStation('') }} options={CONN} /></Field>
      {conn === 'NETWORK' && (
        <div class="grid2">
          <Field label="IP address" hint="Printed on the printer's self-test page"><Input value={address} onValue={setAddress} placeholder="192.168.1.100" inputMode="decimal" /></Field>
          <Field label="Port"><Input value={port} onValue={setPort} inputMode="numeric" /></Field>
        </div>
      )}
      {conn === 'BLUETOOTH' && (
        <Field label="Bluetooth address" hint="Pair the printer with the counter first; its address looks like 00:11:22:AA:BB:CC">
          <Input value={address} onValue={setAddress} placeholder="00:11:22:AA:BB:CC" />
        </Field>
      )}
      {conn === 'WINDOWS' && (helperPrinters.length > 0 ? (
        <Field label="Printer on the computer" hint="The printers the print helper found on its computer">
          <Select value={address} onValue={setAddress} options={[['', 'Choose the printer'], ...[...new Set([...(address ? [address] : []), ...helperPrinters])].map((n) => [n, n] as [string, string])]} />
        </Field>
      ) : (
        <Field label="Printer name on the computer" hint="Choose the print helper below first; its computer's printers are then listed here. Or type the name exactly as in Windows Printers.">
          <Input value={address} onValue={setAddress} maxLength={120} />
        </Field>
      ))}
      <Field label="Printed by" hint={conn === 'WINDOWS'
        ? 'A printer on a Windows computer is printed by the DineX print helper installed on that computer (Devices → Add → Print helper).'
        : 'Network and Bluetooth printers are printed by an Android counter at this outlet (Devices → Add → Counter).'}>
        <Select value={stationOk ? station : ''} onValue={setStation} options={[
          ['', stations.length ? 'Choose a device' : conn === 'WINDOWS' ? 'No print helper registered yet' : 'No counter registered yet'],
          ...stations.map((x) => [x.id, `${x.name} (${x.label}) · seen ${ago(x.lastSeen)}`] as [string, string]),
        ]} />
      </Field>
      <div class="row">
        <Check checked={bill} onChange={setBill}>Print bills here</Check>
        <Check checked={active} onChange={setActive}>In use</Check>
      </div>
      {bill && d.printers.some((x) => x.isBillPrinter && x.id !== p?.id) && <p class="small muted">Only one printer prints bills; the current bill printer will stop printing bills.</p>}
      <ErrorBox error={a.error} />
    </Modal>
  )
}

// ---------------------------------------------------------------- kitchen sections

function Kitchens({ d, reload }: { d: Data; reload: () => void }) {
  const ctx = useOutlet()
  const [edit, setEdit] = useState<KitchenRow | 'new' | null>(null)
  const kitchens = d.menu.kitchens
  const pname = new Map(d.printers.map((p) => [p.id, p.name]))
  const bill = d.printers.find((p) => p.isBillPrinter && p.active)
  return (
    <div class="card flush">
      <div class="card-head">
        <div class="grow"><h2>Kitchen sections</h2><span class="small muted">Sections like Main Kitchen, Tandoor, Bar. KOTs are split by section. Sections are shared by all outlets; where they print is set per outlet.</span></div>
        {ctx.canEdit && <button class="btn" onClick={() => setEdit('new')}>Add section</button>}
      </div>
      {kitchens.length === 0 ? <Empty>No kitchen sections yet.</Empty> : (
        <table class="table">
          <thead><tr><th>Section</th><th>KOT prints on (here)</th><th>Kitchen screen</th><th /></tr></thead>
          <tbody>
            {kitchens.map((k) => (
              <tr key={k.id} class={(ctx.canEdit ? 'click ' : '') + (k.active ? '' : 'off')} onClick={() => ctx.canEdit && setEdit(k)}>
                <td><b>{k.name}</b></td>
                <td>
                  {!k.printKot ? <span class="muted">Not printed (screen only)</span>
                    : k.printerId ? pname.get(k.printerId) ?? 'Printer'
                    : bill ? <span class="muted">{bill.name} (bill printer)</span> : <span class="badge bad">No printer</span>}
                </td>
                <td>{k.showOnScreen ? <span class="badge ok">Shown</span> : <span class="badge grey">Hidden</span>}</td>
                <td>{!k.active && <span class="badge bad">Off</span>}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {edit && <KitchenForm d={d} k={edit === 'new' ? undefined : edit} onClose={() => setEdit(null)} onSaved={() => { setEdit(null); reload() }} />}
    </div>
  )
}

function KitchenForm({ d, k, onClose, onSaved }: { d: Data; k?: KitchenRow; onClose: () => void; onSaved: () => void }) {
  const ctx = useOutlet()
  const [name, setName] = useState(k?.name ?? '')
  const [sort, setSort] = useState(String(k?.sortOrder ?? d.menu.kitchens.length + 1))
  const [active, setActive] = useState(k?.active ?? true)
  const [printer, setPrinter] = useState(k?.printerId ?? '')
  const [printKot, setPrintKot] = useState(k?.printKot ?? true)
  const [screen, setScreen] = useState(k?.showOnScreen ?? true)
  // set once the section is saved, so a retry after a failed second step updates it instead of adding another
  const [kid, setKid] = useState<string | null>(k?.id ?? null)
  const a = useAction()
  const printers = d.printers.filter((p) => p.active || p.id === printer)

  const save = () => a.run(async () => {
    const s = Number(sort.trim() || '0')
    if (!Number.isInteger(s) || s < 0 || s > 9999) throw new Invalid('Order: enter a whole number 0–9999.', 'क्रम: 0–9999 के बीच पूरी संख्या लिखें।')
    if (!printKot && !screen) throw new Invalid('Print the KOT or show it on the kitchen screen (or both).', 'KOT प्रिंट करें या किचन स्क्रीन पर दिखाएँ (या दोनों)।')
    if (k?.active && !active && !(await confirmDialog(`Switch off ${k.name}?`, <p class="muted">For all outlets. Its categories and items stay; set them to another section.</p>, 'Switch off'))) return
    const r = await api.post<{ id: string }>(`${ctx.base}/kitchens`, { id: kid, name: name.trim(), sortOrder: s, active })
    setKid(r.id)
    if (active) await api.post(`${ctx.base}/outlet-kitchens`, { kitchenId: r.id, printerId: printKot ? printer || null : null, printKot, showOnScreen: screen })
    toast(k ? 'Section saved' : 'Section added')
    onSaved()
  })

  return (
    <Modal title={k ? `Section: ${k.name}` : 'New kitchen section'} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button><button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button>
    </>}>
      <div class="grid2">
        <Field label="Name"><Input value={name} onValue={setName} maxLength={30} autoFocus /></Field>
        <Field label="Order"><Input value={sort} onValue={setSort} inputMode="numeric" /></Field>
      </div>
      <Check checked={active} onChange={setActive}>In use (all outlets)</Check>
      <h3>At {ctx.outlet.name}</h3>
      <Check checked={printKot} onChange={setPrintKot}>Print KOTs</Check>
      {printKot && (
        <Field label="Printer" hint="Empty = the bill printer">
          <Select value={printer} onValue={setPrinter} options={[['', 'Bill printer'], ...printers.map((p) => [p.id, p.name + (p.active ? '' : ' (off)')] as [string, string])]} />
        </Field>
      )}
      <Check checked={screen} onChange={setScreen}>Show on kitchen screens</Check>
      <ErrorBox error={a.error} />
    </Modal>
  )
}
