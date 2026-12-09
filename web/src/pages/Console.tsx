// The restaurant's back office: one outlet at a time (switchable), pages chosen from the side menu.

import { createContext } from 'preact'
import type { ComponentType } from 'preact'
import { useContext, useEffect, useState } from 'preact/hooks'
import { useLocation, useRoute } from 'preact-iso'
import { findOutlet, useSession } from '../session'
import type { Business, OutletSummary } from '../types'
import { liveSocket } from '../live'
import { Start } from './admin/Start'
import { Overview } from './admin/Overview'
import { MenuPage } from './admin/Menu'
import { FloorPage } from './admin/Floor'
import { KitchensPage } from './admin/Kitchens'
import { StaffPage } from './admin/Staff'
import { DevicesPage } from './admin/Devices'
import { TeamPage } from './admin/Team'
import { ProfilePage } from './admin/Profile'
import { SettingsPage } from './admin/Settings'
import { BillsPage } from './admin/Bills'
import { DayPage } from './admin/Day'
import { CustomersPage } from './admin/Customers'
import { ExpensesPage } from './admin/Expenses'
import { StockPage } from './admin/Stock'
import { DashboardPage } from './admin/Dashboard'
import { ReportsPage } from './admin/Reports'
import { AskAiPage } from './admin/AskAi'
import { OnlinePage } from './admin/Online'
import { MessagesPage } from './admin/Messages'
import { PayoutsPage } from './admin/Payouts'

export interface OutletCtx {
  outletId: string
  outlet: OutletSummary
  business: Business
  /** "/v1/outlets/<id>" */
  base: string
  /** Live socket path for this outlet. */
  live: string
  role: string
  /** Owner or manager: may change setup. */
  canEdit: boolean
}

const Ctx = createContext<OutletCtx | null>(null)
export function useOutlet(): OutletCtx {
  const c = useContext(Ctx)
  if (!c) throw new Error('no outlet')
  return c
}

type Page = { key: string; label: string; component: ComponentType; roles?: string[] }
const EDIT = ['OWNER', 'MANAGER', 'SUPPORT']
const MONEY = ['OWNER', 'MANAGER', 'ACCOUNTANT', 'SUPPORT']
const GROUPS: [string, Page[]][] = [
  ['Today', [
    { key: 'overview', label: 'Overview', component: Overview },
    { key: 'bills', label: 'Bills', component: BillsPage },
    { key: 'day', label: 'Day & Z report', component: DayPage },
  ]],
  ['Sales', [
    { key: 'dashboard', label: 'Dashboard', component: DashboardPage, roles: MONEY },
    { key: 'reports', label: 'Reports', component: ReportsPage, roles: MONEY },
    { key: 'ai', label: 'Ask AI', component: AskAiPage, roles: ['OWNER', 'MANAGER', 'ACCOUNTANT'] },
  ]],
  ['Menu & floor', [
    { key: 'menu', label: 'Menu', component: MenuPage, roles: EDIT },
    { key: 'floor', label: 'Tables & delivery', component: FloorPage, roles: EDIT },
    { key: 'kitchens', label: 'Kitchens & printers', component: KitchensPage, roles: EDIT },
  ]],
  ['People', [
    { key: 'staff', label: 'Staff & PINs', component: StaffPage, roles: EDIT },
    { key: 'devices', label: 'Devices', component: DevicesPage, roles: EDIT },
    { key: 'team', label: 'Website access', component: TeamPage, roles: ['OWNER', 'SUPPORT'] },
  ]],
  ['Money', [
    { key: 'customers', label: 'Customers & dues', component: CustomersPage, roles: MONEY },
    { key: 'expenses', label: 'Expenses', component: ExpensesPage, roles: MONEY },
    { key: 'stock', label: 'Stock', component: StockPage, roles: MONEY },
    { key: 'payouts', label: 'Zomato & Swiggy payouts', component: PayoutsPage, roles: MONEY },
  ]],
  ['Integrations', [
    { key: 'online', label: 'Zomato & Swiggy', component: OnlinePage, roles: MONEY },
    { key: 'messages', label: 'SMS & WhatsApp', component: MessagesPage, roles: EDIT },
  ]],
  ['Settings', [
    { key: 'start', label: 'Getting started', component: Start, roles: EDIT },
    { key: 'profile', label: 'Restaurant & GST', component: ProfilePage, roles: EDIT },
    { key: 'settings', label: 'Billing settings', component: SettingsPage, roles: EDIT },
  ]],
]
const PAGES = GROUPS.flatMap(([, p]) => p)

export function Console() {
  const s = useSession()
  const { params } = useRoute()
  const { route } = useLocation()
  const [menuOpen, setMenuOpen] = useState(false)
  const oid = params.oid ?? ''
  const rest = params.rest ?? ''
  const found = findOutlet(s, oid)

  useEffect(() => { setMenuOpen(false) }, [rest])
  useEffect(() => { if (!found) route('/', true) }, [found, route])
  if (!found) return null

  const role = found.outlet.role || found.business.role
  const allowed = (p: Page) => !p.roles || p.roles.includes(role)
  const key = rest.split('/')[0] || 'overview'
  const page = PAGES.find((p) => p.key === key && allowed(p)) ?? PAGES[0]!
  const ctx: OutletCtx = {
    outletId: oid, outlet: found.outlet, business: found.business, base: `/v1/outlets/${oid}`, live: `/v1/live?outlet=${oid}`,
    role, canEdit: role === 'OWNER' || role === 'MANAGER',
  }
  const outlets = s.businesses.flatMap((b) => b.outlets.map((o) => ({ b, o })))
  const Comp = page.component

  return (
    <Ctx.Provider value={ctx}>
      <div class="topbar">
        <button onClick={() => setMenuOpen(true)} aria-label="Menu">☰</button>
        <b class="grow">{found.outlet.name}</b>
        <LiveDot path={ctx.live} />
      </div>
      <div class="shell">
        <nav class={'side' + (menuOpen ? ' open' : '')} aria-label="Main">
          <div class="brand"><img src="/logo.png" alt="" />Tellex</div>
          <div class="switch">
            <select aria-label="Outlet" value={oid} onChange={(e) => route(`/o/${e.currentTarget.value}/${key}`)}>
              {outlets.map(({ b, o }) => <option key={o.id} value={o.id}>{s.businesses.length > 1 ? b.name + ' · ' : ''}{o.name}</option>)}
            </select>
          </div>
          {GROUPS.map(([g, pages]) => {
            const shown = pages.filter(allowed)
            if (!shown.length) return null
            return (
              <div key={g}>
                <div class="group">{g}</div>
                {shown.map((p) => <a key={p.key} href={`/o/${oid}/${p.key}`} class={p.key === page.key ? 'on' : ''}>{p.label}</a>)}
              </div>
            )
          })}
          {s.account.admin && <><div class="group">Tellex</div><a href="/admin/businesses">Tellex admin</a></>}
          <div class="foot">
            <div class="row"><LiveDot path={ctx.live} /><span>{s.account.name || s.account.phone}</span></div>
            <div class="small">{roleLabel(role)} · <button class="link" style={{ color: '#9DB8F2' }} onClick={() => void s.signOut()}>Sign out</button></div>
          </div>
        </nav>
        {menuOpen && <div class="backdrop" style={{ zIndex: 35, background: 'rgba(11,31,75,.3)' }} onClick={() => setMenuOpen(false)} />}
        <main class="main">
          {!found.outlet.usable && <div class="warn" style={{ marginBottom: 14 }}>{found.outlet.reason || 'This outlet cannot bill right now.'}</div>}
          <Comp key={oid} />
        </main>
      </div>
    </Ctx.Provider>
  )
}

function LiveDot({ path }: { path: string }) {
  const [up, setUp] = useState(false)
  useEffect(() => { const s = liveSocket(path); setUp(s.up); return s.onStatus(setUp) }, [path])
  return <span class={'live-dot' + (up ? '' : ' off')} title={up ? 'Live updates on' : 'Reconnecting…'} />
}

export function roleLabel(r: string) {
  return ({ OWNER: 'Owner', MANAGER: 'Manager', ACCOUNTANT: 'Accountant', SUPPORT: 'Tellex support' } as Record<string, string>)[r] ?? r
}
