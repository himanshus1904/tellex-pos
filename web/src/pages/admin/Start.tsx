// Getting started: the steps a new outlet goes through before its first bill.

import type { ComponentChildren } from 'preact'
import { useLocation } from 'preact-iso'
import { api } from '../../api'
import { useSession } from '../../session'
import type { DeviceRow, FloorSetup, MenuAdmin, OutletProfile, PrinterRow, Staff } from '../../types'
import { act, ErrorBox, Loaded, PageHead, useAction, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'

type State = { profile: OutletProfile; menu: MenuAdmin; floor: FloorSetup; staff: Staff[]; devices: DeviceRow[]; printers: PrinterRow[] }

export function Start() {
  const ctx = useOutlet()
  const s = useSession()
  const { route } = useLocation()
  const load = useLoad(async (): Promise<State> => {
    const [profile, menu, floor, staff, devices, printers] = await Promise.all([
      api.get<OutletProfile>(`${ctx.base}/profile`), api.get<MenuAdmin>(`${ctx.base}/menu`), api.get<FloorSetup>(`${ctx.base}/floor-setup`),
      api.get<Staff[]>(`/v1/businesses/${ctx.business.id}/staff`), api.get<DeviceRow[]>(`${ctx.base}/registered-devices`), api.get<PrinterRow[]>(`${ctx.base}/printers`),
    ])
    return { profile, menu, floor, staff, devices, printers }
  }, [ctx.base])
  const a = useAction()

  const sample = async (withMenu: boolean, tables: number, done: string) => {
    await act(() => api.post(`${ctx.base}/sample`, { withMenu, tables }), done)
    load.reload()
  }
  const go = (page: string) => route(`/o/${ctx.outletId}/${page}`)

  return (
    <>
      <PageHead title="Getting started" sub={`Set up ${ctx.outlet.name} for its first bill. You can change everything later.`} />
      <Loaded load={load}>{(st) => {
        const p = st.profile
        const items = st.menu.items.filter((i) => i.active).length
        const tables = st.floor.tables.filter((t) => t.active).length
        const staff = st.staff.filter((x) => x.active && x.hasPin && (x.allOutlets || x.outlets.includes(ctx.outletId))).length
        const devices = st.devices.filter((d) => d.active).length
        const printers = st.printers.filter((x) => x.active).length
        const profileOk = p.name.trim().length >= 2 && p.address.trim() !== '' && (p.taxMode === 'NO_GST' || p.gstin.trim() !== '')
        const ready = profileOk && items > 0 && staff > 0 && devices > 0

        const finish = () => a.run(async () => {
          await api.put(`${ctx.base}/profile`, { ...p, setupDone: true })
          await s.reload()
          route(`/o/${ctx.outletId}/overview`)
        }, 'Setup finished')

        return (
          <div class="stack">
            <Step n={1} done={profileOk} title="Restaurant & GST" text={profileOk ? `${p.name}${p.gstin ? ' · GSTIN ' + p.gstin : ''}` : 'Name, address, GSTIN and FSSAI for the bill.'}>
              <button class="btn ghost" onClick={() => go('profile')}>{profileOk ? 'Edit' : 'Fill in'}</button>
            </Step>
            <Step n={2} done={items > 0} title="Menu" text={items > 0 ? `${items} items in ${st.menu.categories.length} categories.` : 'Add your items, or start from a sample menu and change it.'}>
              {items === 0 && ctx.canEdit && <button class="btn ghost" onClick={() => void sample(true, 0, 'Sample menu added')}>Load sample menu</button>}
              <button class="btn ghost" onClick={() => go('menu')}>{items > 0 ? 'Edit menu' : 'Add items'}</button>
            </Step>
            <Step n={3} done={tables > 0} title="Tables" text={tables > 0 ? `${tables} tables.` : 'Needed for dine-in. Skip if you only do takeaway and delivery.'}>
              {tables === 0 && ctx.canEdit && <button class="btn ghost" onClick={() => void sample(false, 10, '10 tables added')}>Add 10 tables</button>}
              <button class="btn ghost" onClick={() => go('floor')}>{tables > 0 ? 'Edit tables' : 'Set up tables'}</button>
            </Step>
            <Step n={4} done={staff > 0} title="Staff with PINs" text={staff > 0 ? `${staff} people can sign in here.` : 'Cashiers and waiters sign in on devices with a PIN.'}>
              <button class="btn ghost" onClick={() => go('staff')}>{staff > 0 ? 'Manage staff' : 'Add staff'}</button>
            </Step>
            <Step n={5} done={devices > 0} title="Devices" text={devices > 0 ? `${devices} registered.` : 'Register the counter (Android or browser), waiter phones and kitchen screens.'}>
              <button class="btn ghost" onClick={() => go('devices')}>{devices > 0 ? 'Manage devices' : 'Add device'}</button>
            </Step>
            <Step n={6} done={printers > 0} title="Printers" text={printers > 0 ? `${printers} printers.` : 'Bill and KOT printers. Optional if the kitchen uses a screen.'} optional>
              <button class="btn ghost" onClick={() => go('kitchens')}>{printers > 0 ? 'Manage printers' : 'Add printer'}</button>
            </Step>
            <div class="card row">
              <div class="grow">
                <h2>{p.setupDone ? 'Setup is finished' : ready ? 'Ready for the first bill' : 'Finish the steps above'}</h2>
                <p class="muted small">{ready ? 'Open the day on the counter and take the first order.' : 'Steps 1, 2, 4 and 5 are needed before billing.'}</p>
              </div>
              {ctx.canEdit && !p.setupDone && <button class="btn big" disabled={!ready || a.busy} onClick={() => void finish()}>Finish setup</button>}
            </div>
            <ErrorBox error={a.error} />
          </div>
        )
      }}</Loaded>
    </>
  )
}

function Step({ n, done, title, text, optional, children }: { n: number; done: boolean; title: string; text: string; optional?: boolean; children?: ComponentChildren }) {
  return (
    <div class="card row">
      <span class={'badge ' + (done ? 'ok' : optional ? 'grey' : 'run')} style={{ fontSize: 15, minWidth: 30, textAlign: 'center' }}>{done ? '✓' : n}</span>
      <div class="grow"><h3 style={{ margin: 0 }}>{title}{optional && <span class="muted small"> (optional)</span>}</h3><p class="muted small" style={{ margin: 0 }}>{text}</p></div>
      <div class="row">{children}</div>
    </div>
  )
}
