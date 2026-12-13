// The restaurant's back office: one outlet at a time (switchable), pages chosen from the side menu.

import { createContext } from 'preact'
import type { ComponentType } from 'preact'
import { useContext, useEffect, useRef, useState } from 'preact/hooks'
import { useLocation, useRoute } from 'preact-iso'
import { findOutlet, useSession } from '../session'
import type { Business, OutletSummary } from '../types'
import { liveSocket, useLive } from '../live'
import { applyTheme } from '../theme'
import { BRAND } from '../brand'
import { Copyright, UserMenu } from '../ui/chrome'
import { Icon, type IconName } from '../ui/icons'
import { useDismiss } from '../ui/kit'
import { Start } from './admin/Start'
import { Overview } from './admin/Overview'
import { MenuPage } from './admin/Menu'
import { FloorPage } from './admin/Floor'
import { KitchensPage } from './admin/Kitchens'
import { StaffPage } from './admin/Staff'
import { DevicesPage } from './admin/Devices'
import { TeamPage } from './admin/Team'
import { ProfilePage } from './admin/Profile'
import { ColoursPage, SettingsPage } from './admin/Settings'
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

type Page = { key: string; label: string; icon: IconName; component: ComponentType; roles?: string[] }
const EDIT = ['OWNER', 'MANAGER', 'SUPPORT']
const MONEY = ['OWNER', 'MANAGER', 'ACCOUNTANT', 'SUPPORT']
const GROUPS: [string, Page[]][] = [
  ['Today', [
    { key: 'overview', icon: 'overview', label: 'Overview', component: Overview },
    { key: 'bills', icon: 'bills', label: 'Bills', component: BillsPage },
    { key: 'day', icon: 'day', label: 'Day & Z report', component: DayPage },
  ]],
  ['Sales', [
    { key: 'dashboard', icon: 'dashboard', label: 'Dashboard', component: DashboardPage, roles: MONEY },
    { key: 'reports', icon: 'reports', label: 'Reports', component: ReportsPage, roles: MONEY },
    { key: 'ai', icon: 'ai', label: 'Ask AI', component: AskAiPage, roles: ['OWNER', 'MANAGER', 'ACCOUNTANT'] },
  ]],
  ['Menu & floor', [
    { key: 'menu', icon: 'menu', label: 'Menu', component: MenuPage, roles: EDIT },
    { key: 'floor', icon: 'tables', label: 'Tables & delivery', component: FloorPage, roles: EDIT },
    { key: 'kitchens', icon: 'kitchen', label: 'Kitchens & printers', component: KitchensPage, roles: EDIT },
  ]],
  ['People', [
    { key: 'staff', icon: 'staff', label: 'Staff & PINs', component: StaffPage, roles: EDIT },
    { key: 'devices', icon: 'devices', label: 'Devices', component: DevicesPage, roles: EDIT },
    { key: 'team', icon: 'access', label: 'Website access', component: TeamPage, roles: ['OWNER', 'SUPPORT'] },
  ]],
  ['Money', [
    { key: 'customers', icon: 'customers', label: 'Customers & dues', component: CustomersPage, roles: MONEY },
    { key: 'expenses', icon: 'expenses', label: 'Expenses', component: ExpensesPage, roles: MONEY },
    { key: 'stock', icon: 'stock', label: 'Stock', component: StockPage, roles: MONEY },
    { key: 'payouts', icon: 'payouts', label: 'Zomato & Swiggy payouts', component: PayoutsPage, roles: MONEY },
  ]],
  ['Integrations', [
    { key: 'online', icon: 'online', label: 'Zomato & Swiggy', component: OnlinePage, roles: MONEY },
    { key: 'messages', icon: 'messages', label: 'SMS & WhatsApp', component: MessagesPage, roles: EDIT },
  ]],
  ['Settings', [
    { key: 'start', icon: 'start', label: 'Getting started', component: Start, roles: EDIT },
    { key: 'profile', icon: 'restaurant', label: 'Restaurant & GST', component: ProfilePage, roles: EDIT },
    { key: 'colours', icon: 'palette', label: 'Colours', component: ColoursPage, roles: ['OWNER'] },
    { key: 'settings', icon: 'settings', label: 'Billing settings', component: SettingsPage, roles: EDIT },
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
  // this restaurant's colour, from the business list; the owner changing it anywhere pings 'theme' and the list is read again
  const themeKey = found ? JSON.stringify(found.business.theme ?? null) : ''
  useEffect(() => {
    if (!found) return
    applyTheme(found.business.theme)
    return () => { applyTheme(null) }   // leaving the console (sign out, admin pages) is back to the default
  }, [themeKey]) // eslint-disable-line react-hooks/exhaustive-deps
  useLive(found ? `/v1/live?outlet=${oid}` : null, ['theme'], () => { void s.reload() })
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
      <div class="shell">
        <nav class={'side' + (menuOpen ? ' open' : '')} aria-label="Main">
          <button class="x side-close" onClick={() => setMenuOpen(false)} aria-label="Close menu"><Icon name="close" /></button>
          <div class="brand"><img class="word" src="/logo.svg" alt={BRAND.product} /><img class="mark" src="/mark.svg" alt={BRAND.product} /></div>
          {GROUPS.map(([g, pages]) => {
            const shown = pages.filter(allowed)
            if (!shown.length) return null
            return (
              <div key={g}>
                <div class="group">{g}</div>
                {shown.map((p) => (
                  <a key={p.key} href={`/o/${oid}/${p.key}`} class={p.key === page.key ? 'on' : ''} title={p.label} aria-current={p.key === page.key ? 'page' : undefined} onClick={() => setMenuOpen(false)}>
                    <Icon name={p.icon} /><span class="lbl">{p.label}</span>
                  </a>
                ))}
              </div>
            )
          })}
          {s.account.admin && <><div class="group">{BRAND.product}</div><a href="/admin/businesses" title={`${BRAND.product} admin`}><Icon name="shield" /><span class="lbl">{BRAND.product} admin</span></a></>}
          <div class="foot">{roleLabel(role)}</div>
        </nav>
        {menuOpen && <div class="scrim" onClick={() => setMenuOpen(false)} />}
        <div class="main-col">
          <header class="topbar">
            <button class="x menu-btn" onClick={() => setMenuOpen(true)} aria-label="Menu"><Icon name="hamburger" size={20} /></button>
            <OutletSwitcher outlets={outlets} current={oid} multiBusiness={s.businesses.length > 1} onPick={(id) => route(`/o/${id}/${key}`)} />
            <span class="grow" />
            <LivePill path={ctx.live} />
            <UserMenu name={s.account.name || s.account.phone} phone={s.account.phone} role={roleLabel(role)} onSignOut={() => void s.signOut()} />
          </header>
          <main class="main">
            {!found.outlet.usable && <div class="warn mb4">{found.outlet.reason || 'This outlet cannot bill right now.'}</div>}
            <Comp key={oid} />
          </main>
          <Copyright />
        </div>
      </div>
    </Ctx.Provider>
  )
}

function OutletSwitcher({ outlets, current, multiBusiness, onPick }: { outlets: { b: Business; o: OutletSummary }[]; current: string; multiBusiness: boolean; onPick: (id: string) => void }) {
  const [open, setOpen] = useState(false)
  const box = useRef<HTMLDivElement>(null)
  useDismiss(open, box, () => setOpen(false))
  const cur = outlets.find(({ o }) => o.id === current)
  const label = cur ? (multiBusiness ? cur.b.name + ' · ' : '') + cur.o.name : ''
  const many = outlets.length > 1
  return (
    <div class="switcher" ref={box}>
      <button type="button" aria-haspopup={many ? 'listbox' : undefined} aria-expanded={many ? open : undefined} aria-label="Outlet" disabled={!many} onClick={() => many && setOpen(!open)}>
        <Icon name="restaurant" /><span class="name">{label}</span>{many && <Icon name="updown" size={14} />}
      </button>
      {open && (
        <div class="pop" role="listbox" aria-label="Outlets">
          {outlets.map(({ b, o }) => (
            <button key={o.id} type="button" role="option" aria-selected={o.id === current} class={o.id === current ? 'on' : ''} onClick={() => { setOpen(false); onPick(o.id) }}>
              <span class="grow">{multiBusiness ? b.name + ' · ' : ''}{o.name}</span>{o.id === current && <Icon name="check" size={16} />}
            </button>
          ))}
        </div>
      )}
    </div>
  )
}

function LivePill({ path }: { path: string }) {
  const [up, setUp] = useState(false)
  useEffect(() => { const s = liveSocket(path); setUp(s.up); return s.onStatus(setUp) }, [path])
  return <span class={'live-pill' + (up ? '' : ' off')} role="status" title={up ? 'Live updates on' : 'Reconnecting…'}><span class={'live-dot' + (up ? '' : ' off')} />{up ? 'Live' : 'Reconnecting…'}</span>
}

export function roleLabel(r: string) {
  return ({ OWNER: 'Owner', MANAGER: 'Manager', ACCOUNTANT: 'Accountant', SUPPORT: `${BRAND.product} support` } as Record<string, string>)[r] ?? r
}
