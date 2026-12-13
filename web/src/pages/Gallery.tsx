// Design gallery: every token and shared component in one place, plus sample screens with made-up data.
// Only compiled in when the site is built with VITE_GALLERY=1 (Vercel preview builds), never in production.

import { useState } from 'preact/hooks'
import { BRAND } from '../brand'
import { Copyright } from '../ui/chrome'
import { Icon, type IconName } from '../ui/icons'
import { Banner, Button, Drawer, Empty, Field, Input, Modal, PageHead, Segmented, Skeletons, StatTile, Switch, Tabs } from '../ui/kit'
import { toast } from '../ui/kit'

const SWATCHES = ['brand', 'brand-mid', 'brand-bright', 'brand-dark', 'brand-soft', 'brand-text', 'ink', 'muted', 'paper', 'sunken', 'line', 'line-strong', 'pay', 'run', 'info', 'danger']
const ICONS: IconName[] = ['overview', 'bills', 'day', 'dashboard', 'reports', 'ai', 'menu', 'tables', 'kitchen', 'staff', 'devices', 'access', 'customers', 'expenses', 'stock', 'payouts', 'online', 'messages', 'settings', 'search', 'plus', 'check', 'trash', 'edit', 'download', 'upload', 'qr', 'printer', 'bell', 'clock']

function Section({ title, children }: { title: string; children: preact.ComponentChildren }) {
  return <section class="card stack"><h2>{title}</h2>{children}</section>
}

export function Gallery() {
  const [tab, setTab] = useState<'parts' | 'screens'>('parts')
  const [seg, setSeg] = useState<'today' | 'week' | 'month'>('today')
  const [on, setOn] = useState(true)
  const [modal, setModal] = useState(false)
  const [drawer, setDrawer] = useState(false)
  const [t2, setT2] = useState<'a' | 'b'>('a')
  return (
    <div class="main" style={{ maxWidth: 1100, margin: '0 auto' }}>
      <PageHead title={`${BRAND.product} design gallery`} sub="Tokens and shared components. Not part of the product." />
      <Tabs tabs={[['parts', 'Parts'], ['screens', 'Sample screens']]} on={tab} set={setTab} />
      {tab === 'parts' ? (
        <div class="stack loose">
          <Section title="Colours">
            <div class="row">{SWATCHES.map((s) => (
              <div key={s} style={{ width: 96 }}><div style={{ height: 44, borderRadius: 8, background: `var(--${s})`, border: '1px solid var(--line)' }} /><div class="small muted mt1">--{s}</div></div>
            ))}</div>
          </Section>
          <Section title="Type">
            <h1>Page title 24 · Sales dashboard</h1><h2>Section 16 · Top items</h2><p>Body 14 · ₹18,450.00 on 128 bills. Numbers line up: 1,111 and 8,888.</p><p class="small muted">Small 12.5 · Updated just now</p>
          </Section>
          <Section title="Buttons">
            <div class="row">
              <Button>Primary</Button><Button kind="ghost">Secondary</Button><Button kind="quiet">Quiet</Button><Button kind="danger">Delete</Button><Button kind="danger-ghost">Remove</Button><Button kind="ok">Paid</Button>
              <Button icon="plus">With icon</Button><Button busy>Saving</Button><Button disabled>Disabled</Button><Button small kind="ghost" icon="edit">Small</Button><Button iconOnly kind="ghost" icon="trash" label="Delete" />
            </div>
          </Section>
          <Section title="Inputs">
            <div class="grid3">
              <Field label="Mobile number"><Input value="" onValue={() => {}} prefix="+91" placeholder="98765 43210" /></Field>
              <Field label="Search"><Input value="" onValue={() => {}} icon="search" placeholder="Search items" /></Field>
              <Field label="Code"><Input class="code" value="482913" onValue={() => {}} /></Field>
              <Field label="Select"><select class="select"><option>All categories</option></select></Field>
              <Switch checked={on} onChange={setOn}>Sound for new orders</Switch>
              <Segmented options={[['today', 'Today'], ['week', 'Week'], ['month', 'Month']]} value={seg} onChange={setSeg} label="Range" />
            </div>
          </Section>
          <Section title="Messages and status">
            <Banner kind="info">A test server: no SMS is sent.</Banner><Banner kind="warn">3 print jobs need attention.</Banner><Banner kind="ok">Setup finished.</Banner><Banner kind="err">The file could not be read.</Banner>
            <div class="row"><span class="badge">Brand</span><span class="badge ok dot">Paid</span><span class="badge run dot">Running</span><span class="badge bad dot">Overdue</span><span class="badge info">Info</span><span class="badge grey">Closed</span></div>
          </Section>
          <Section title="Tiles, table, tabs">
            <div class="tiles"><StatTile label="Net sales" value="₹8,329" icon="dashboard" change={{ text: '12% vs yesterday', dir: 'up' }} /><StatTile label="Bills" value="12" icon="bills" /><StatTile label="Discounts" value="₹59" change={{ text: '3% of sales', dir: 'down' }} /></div>
            <Tabs tabs={[['a', 'Items'], ['b', 'Categories']]} on={t2} set={setT2} />
            <div class="card flush"><table class="table"><thead><tr><th>Item</th><th>Category</th><th class="num">Price</th><th /></tr></thead><tbody>
              {[['Dal Tadka', 'Main Course', '180.00'], ['Butter Naan', 'Breads', '50.00'], ['Masala Chai', 'Beverages', '30.00']].map(([n, c, p]) => <tr key={n} class="click"><td>{n}</td><td>{c}</td><td class="num">₹{p}</td><td class="right"><span class="badge ok dot">On</span></td></tr>)}
            </tbody></table></div>
          </Section>
          <Section title="Empty, loading, dialogs">
            <Empty icon="payouts" title="No payout files yet" action={<Button kind="ghost" icon="upload">Upload a file</Button>}>Upload a Zomato or Swiggy payout file to check it.</Empty>
            <Skeletons />
            <div class="row"><Button kind="ghost" onClick={() => setModal(true)}>Open dialog</Button><Button kind="ghost" onClick={() => setDrawer(true)}>Open side panel</Button><Button kind="ghost" onClick={() => toast('Saved')}>Toast</Button><Button kind="ghost" onClick={() => toast('Something went wrong', 'bad')}>Error toast</Button></div>
          </Section>
          <Section title="Icons"><div class="row" style={{ gap: 18 }}>{ICONS.map((i) => <span key={i} title={i}><Icon name={i} size={22} /></span>)}</div></Section>
        </div>
      ) : (
        <div class="stack loose">
          <Section title="Overview">
            <div class="tiles"><StatTile label="Net sales" value="₹18,450" icon="dashboard" change={{ text: '8% vs last Sunday', dir: 'up' }} /><StatTile label="Bills" value="42" icon="bills" /><StatTile label="Average bill" value="₹439" /><StatTile label="Running" value="3" icon="clock" /></div>
          </Section>
          <Section title="Counter: tables and an order">
            <div class="tables">{['T1', 'T2', 'T3', 'T4', 'T5'].map((t, i) => <div key={t} class={'tbl' + (i === 3 ? ' busy' : i === 1 ? ' billed' : '')}><b>{t}</b><span class="small muted">{i === 3 ? '₹510 · 12 min' : '4 seats'}</span></div>)}</div>
          </Section>
          <Section title="Kitchen ticket">
            <div class="kds" style={{ borderRadius: 14, overflow: 'hidden' }}><div class="tickets">
              {(['', 'cooking', 'late', 'ready'] as const).map((c, i) => (
                <div key={i} class={'ticket ' + c}><div class="ticket-head"><span class="grow">KOT {i + 1} · Table T{i + 1}</span><span>{[2, 9, 21, 12][i]} min</span></div>
                  <ul><li>2 × Dal Tadka</li><li>1 × Butter Naan</li></ul><div class="ticket-foot"><button class="btn">{c === 'ready' ? 'Done' : c === 'cooking' ? 'Ready' : 'Start'}</button></div></div>
              ))}
            </div></div>
          </Section>
        </div>
      )}
      <Copyright />
      {modal && <Modal title="A dialog" onClose={() => setModal(false)} foot={<Button onClick={() => setModal(false)}>Done</Button>}><p>Short confirmations and small forms.</p></Modal>}
      {drawer && <Drawer title="A side panel" onClose={() => setDrawer(false)} foot={<Button onClick={() => setDrawer(false)}>Save</Button>}><p>Longer edit forms, like a menu item, slide in from the right.</p></Drawer>}
    </div>
  )
}
