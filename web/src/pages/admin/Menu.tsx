// Menu: shared by every outlet of the business; this outlet can change its own prices, GST, kitchen, and hide items.

import { useMemo, useState } from 'preact/hooks'
import { api } from '../../api'
import { GST_RATES, money, parseRupees, pct, rupees } from '../../format'
import { useLive } from '../../live'
import type {
  AddonGroupRow, AddonOptionRow, CategoryRow, ItemRow, MenuAdmin, MenuImportRes, PriceOverride, Prices, VariantRow,
} from '../../types'
import { act, Check, confirmDialog, Drawer, Empty, ErrorBox, Field, Input, Invalid, Loaded, Modal, PageHead, Select, Tabs, toast, useAction, useLoad, Veg } from '../../ui/kit'
import { useOutlet } from '../Console'

// ---------------------------------------------------------------- prices typed as text, parsed exactly on save

const PKEYS = ['dineIn', 'takeaway', 'delivery', 'swiggy', 'zomato'] as const
type PKey = (typeof PKEYS)[number]
type PriceText = Record<PKey, string>
const PLABEL: Record<PKey, string> = { dineIn: 'Dine-in', takeaway: 'Takeaway', delivery: 'Delivery', swiggy: 'Swiggy', zomato: 'Zomato' }

const toText = (p: number | null | undefined) => (p === null || p === undefined ? '' : rupees(p))
const priceText = (p: Prices | PriceOverride | undefined): PriceText =>
  Object.fromEntries(PKEYS.map((k) => [k, toText(p?.[k])])) as PriceText

function onePrice(label: string, t: string): number | null {
  if (!t.trim()) return null
  const p = parseRupees(t)
  if (p === null || p <= 0) throw new Invalid(`${label}: enter a valid price.`, `${label}: सही कीमत लिखें।`)
  return p
}
/** Menu prices: dine-in needed, the others optional (empty = same as dine-in). */
function parsePrices(t: PriceText): Prices {
  const dineIn = onePrice(PLABEL.dineIn, t.dineIn)
  if (dineIn === null) throw new Invalid('Enter the dine-in price.', 'डाइन-इन कीमत लिखें।')
  return { dineIn, takeaway: onePrice(PLABEL.takeaway, t.takeaway), delivery: onePrice(PLABEL.delivery, t.delivery), swiggy: onePrice(PLABEL.swiggy, t.swiggy), zomato: onePrice(PLABEL.zomato, t.zomato) }
}
/** Outlet prices: every one optional (empty = the menu price). */
function parseOverride(t: PriceText): PriceOverride {
  return Object.fromEntries(PKEYS.map((k) => [k, onePrice(PLABEL[k], t[k])])) as PriceOverride
}

function PriceFields({ value, set, hint, disabled }: { value: PriceText; set: (v: PriceText) => void; hint: (k: PKey) => string; disabled?: boolean }) {
  return (
    <div class="grid3">
      {PKEYS.map((k) => (
        <Field key={k} label={PLABEL[k] + ' (₹)'}>
          <Input value={value[k]} onValue={(v) => set({ ...value, [k]: v })} inputMode="decimal" placeholder={hint(k)} disabled={disabled} />
        </Field>
      ))}
    </div>
  )
}

const int = (t: string, label: string, min = 0, max = 1_000_000) => {
  const n = Number(t.trim() || '0')
  if (!Number.isInteger(n) || n < min || n > max) throw new Invalid(`${label}: enter a whole number ${min}–${max}.`, `${label}: ${min}–${max} के बीच पूरी संख्या लिखें।`)
  return n
}

const gstOptions = (blank: string): [string, string][] => [['', blank], ...GST_RATES.map((b) => [String(b), pct(b)] as [string, string])]

// ---------------------------------------------------------------- page

type Tab = 'items' | 'cats' | 'addons' | 'import'

export function MenuPage() {
  const ctx = useOutlet()
  const load = useLoad(() => api.get<MenuAdmin>(`${ctx.base}/menu`), [ctx.base])
  useLive(ctx.live, ['menu'], load.reload)
  const [tab, setTab] = useState<Tab>('items')
  return (
    <>
      <PageHead title="Menu" sub="The menu is shared by all your outlets. Prices, GST and kitchen can be changed for this outlet only." />
      <Tabs tabs={[['items', 'Items'], ['cats', 'Categories'], ['addons', 'Sizes & add-ons'], ['import', 'Import']]} on={tab} set={setTab} />
      <Loaded load={load}>
        {(m) => tab === 'items' ? <Items m={m} reload={load.reload} />
          : tab === 'cats' ? <Categories m={m} reload={load.reload} />
          : tab === 'addons' ? <Addons m={m} reload={load.reload} />
          : <Import reload={load.reload} empty={m.items.length === 0} />}
      </Loaded>
    </>
  )
}

type P = { m: MenuAdmin; reload: () => void }

// ---------------------------------------------------------------- items

function Items({ m, reload }: P) {
  const ctx = useOutlet()
  const [cat, setCat] = useState('')
  const [q, setQ] = useState('')
  const [edit, setEdit] = useState<string | null>(null) // item id, or 'new'
  const catName = useMemo(() => new Map(m.categories.map((c) => [c.id, c.name])), [m.categories])
  const query = q.trim().toLowerCase()
  // in the order the counter shows them: category, then the item's own order, then name
  const catOrder = useMemo(() => new Map(m.categories.map((c, n) => [c.id, n])), [m.categories])
  const rows = m.items.filter((i) => (!cat || i.categoryId === cat) &&
    (!query || i.name.toLowerCase().includes(query) || i.code.toLowerCase().includes(query) || i.nameHi.includes(q.trim())))
    .sort((a, b) => (catOrder.get(a.categoryId) ?? 0) - (catOrder.get(b.categoryId) ?? 0) || a.sortOrder - b.sortOrder || a.name.localeCompare(b.name))
  const editing = edit && edit !== 'new' ? m.items.find((i) => i.id === edit) : undefined

  const setAvailable = (i: ItemRow, available: boolean) =>
    act(() => api.post(`${ctx.base}/items/${i.id}/available`, { available }), available ? `${i.name} is available` : `${i.name} marked out of stock`).then(reload)

  if (m.items.length === 0 && m.categories.length === 0)
    return <Empty>No menu yet. Add a category first, or use Import to load a CSV file or a sample menu.</Empty>

  const countIn = (id: string) => m.items.filter((i) => i.categoryId === id).length

  return (
    <div class="menu-split">
      <nav class="cat-rail" aria-label="Categories">
        <button class={'cat-item' + (cat === '' ? ' on' : '')} aria-pressed={cat === ''} onClick={() => setCat('')}>All items<span class="count">{m.items.length}</span></button>
        {m.categories.map((c) => (
          <button key={c.id} class={'cat-item' + (cat === c.id ? ' on' : '') + (c.active ? '' : ' off')} aria-pressed={cat === c.id} onClick={() => setCat(c.id)}>
            <span class="name">{c.name}</span><span class="count">{countIn(c.id)}</span>
          </button>
        ))}
      </nav>
      <div class="card flush">
        <div class="card-head">
          <select class="select cat-select" value={cat} onChange={(e) => setCat(e.currentTarget.value)} aria-label="Category">
            <option value="">All categories</option>
            {m.categories.map((c) => <option key={c.id} value={c.id}>{c.name}{c.active ? '' : ' (off)'}</option>)}
          </select>
          <div class="grow"><Input value={q} onValue={setQ} placeholder="Search name or code" type="search" /></div>
          {ctx.canEdit && <button class="btn" onClick={() => setEdit('new')} disabled={m.categories.length === 0}>Add item</button>}
        </div>
        <div class="scroll">
          <table class="table">
            <thead><tr><th /><th>Code</th><th>Name</th><th>Category</th><th class="right">Dine-in</th><th>GST</th><th>Available</th><th /></tr></thead>
            <tbody>
              {rows.map((i) => {
                const own = i.priceOverride.dineIn
                const tax = i.taxOverride ?? i.taxBps
                return (
                  <tr key={i.id} class={(ctx.canEdit ? 'click ' : '') + (i.active ? '' : 'off')} onClick={() => ctx.canEdit && setEdit(i.id)}>
                    <td><Veg veg={i.isVeg} /></td>
                    <td class="mono">{i.code}</td>
                    <td>{i.name}{i.nameHi && <div class="small muted hi">{i.nameHi}</div>}</td>
                    <td>{catName.get(i.categoryId) ?? ''}</td>
                    <td class="right num">
                      {own != null ? <>{money(own)}<div class="small muted">menu {money(i.prices.dineIn)}</div></> : money(i.prices.dineIn)}
                    </td>
                    <td>{tax == null ? <span class="muted">default</span> : pct(tax)}</td>
                    <td onClick={(e) => e.stopPropagation()}>
                      <Check checked={i.available} onChange={(v) => void setAvailable(i, v)}>{i.available ? 'Yes' : 'Out'}</Check>
                    </td>
                    <td>
                      <div class="row tight">
                        {i.hidden && <span class="badge grey">Hidden here</span>}
                        {!i.active && <span class="badge bad">Off</span>}
                        {i.trackStock && <span class="badge">Stock {i.stockQty}</span>}
                      </div>
                    </td>
                  </tr>
                )
              })}
            </tbody>
          </table>
          {rows.length === 0 && <Empty>No items match.</Empty>}
        </div>
        {edit === 'new' && <ItemEditor m={m} defaultCat={cat} onClose={() => setEdit(null)} onSaved={(id) => { reload(); setEdit(id) }} />}
        {editing && <ItemEditor key={editing.id} m={m} item={editing} onClose={() => setEdit(null)} onSaved={() => reload()} />}
      </div>
    </div>
  )
}

type ETab = 'item' | 'outlet' | 'sizes' | 'addons'

function ItemEditor({ m, item, defaultCat, onClose, onSaved }: {
  m: MenuAdmin; item?: ItemRow; defaultCat?: string; onClose: () => void; onSaved: (id: string) => void
}) {
  const [tab, setTab] = useState<ETab>('item')
  return (
    <Drawer title={item ? item.name : 'New item'} onClose={onClose} wide>
      {item && <Tabs tabs={[['item', 'Item'], ['outlet', 'This outlet'], ['sizes', 'Sizes'], ['addons', 'Add-ons']]} on={tab} set={setTab} />}
      {tab === 'item' && <ItemForm m={m} item={item} defaultCat={defaultCat} onSaved={onSaved} />}
      {item && tab === 'outlet' && <OutletForm m={m} item={item} onSaved={() => onSaved(item.id)} />}
      {item && tab === 'sizes' && <Sizes m={m} item={item} onSaved={() => onSaved(item.id)} />}
      {item && tab === 'addons' && <ItemGroups m={m} item={item} onSaved={() => onSaved(item.id)} />}
    </Drawer>
  )
}

function ItemForm({ m, item, defaultCat, onSaved }: { m: MenuAdmin; item?: ItemRow; defaultCat?: string; onSaved: (id: string) => void }) {
  const ctx = useOutlet()
  const [f, setF] = useState({
    code: item?.code ?? '', name: item?.name ?? '', nameHi: item?.nameHi ?? '', categoryId: item?.categoryId ?? defaultCat ?? m.categories[0]?.id ?? '',
    kitchenId: item?.kitchenId ?? '', isVeg: item?.isVeg ?? true, tax: item?.taxBps == null ? '' : String(item.taxBps),
    trackStock: item?.trackStock ?? false, lowStockAlert: String(item?.lowStockAlert ?? 0), sortOrder: String(item?.sortOrder ?? 0), active: item?.active ?? true,
  })
  const [prices, setPrices] = useState(priceText(item?.prices))
  const a = useAction()
  const set = (p: Partial<typeof f>) => setF({ ...f, ...p })

  const save = () => a.run(async () => {
    if (!f.categoryId) throw new Invalid('Choose a category.', 'कैटेगरी चुनें।')
    const body = {
      id: item?.id ?? null, code: f.code.trim(), name: f.name.trim(), nameHi: f.nameHi.trim(), categoryId: f.categoryId,
      kitchenId: f.kitchenId || null, isVeg: f.isVeg, taxBps: f.tax === '' ? null : Number(f.tax), prices: parsePrices(prices),
      trackStock: f.trackStock, lowStockAlert: int(f.lowStockAlert, 'Low stock alert'), sortOrder: int(f.sortOrder, 'Order'), active: f.active,
    }
    const r = await api.post<{ id: string }>(`${ctx.base}/items`, body)
    toast(item ? 'Item saved' : 'Item added')
    onSaved(r.id)
  })

  return (
    <form class="stack" onSubmit={(e) => { e.preventDefault(); void save() }}>
      <div class="grid3">
        <Field label="Code" hint="Letters, numbers, - or _ (up to 20)"><Input value={f.code} onValue={(v) => set({ code: v.toUpperCase() })} maxLength={20} autoFocus={!item} /></Field>
        <Field label="Name"><Input value={f.name} onValue={(v) => set({ name: v })} maxLength={60} /></Field>
        <Field label="Name in Hindi" hint="Optional; printed on KOTs"><Input value={f.nameHi} onValue={(v) => set({ nameHi: v })} maxLength={60} /></Field>
        <Field label="Category"><Select value={f.categoryId} onValue={(v) => set({ categoryId: v })} options={m.categories.map((c) => [c.id, c.name + (c.active ? '' : ' (off)')])} /></Field>
        <Field label="Kitchen section"><Select value={f.kitchenId} onValue={(v) => set({ kitchenId: v })} options={[['', "Category's kitchen"], ...m.kitchens.map((k) => [k.id, k.name] as [string, string])]} /></Field>
        <Field label="GST"><Select value={f.tax} onValue={(v) => set({ tax: v })} options={gstOptions('Outlet default')} /></Field>
      </div>
      <h3>Prices</h3>
      <PriceFields value={prices} set={setPrices} hint={(k) => (k === 'dineIn' ? 'Required' : 'Same as dine-in')} />
      <div class="grid3">
        <Field label="Order in list"><Input value={f.sortOrder} onValue={(v) => set({ sortOrder: v })} inputMode="numeric" /></Field>
        <Field label="Low stock alert at" hint="Only when stock is tracked"><Input value={f.lowStockAlert} onValue={(v) => set({ lowStockAlert: v })} inputMode="numeric" disabled={!f.trackStock} /></Field>
      </div>
      <div class="row">
        <Check checked={f.isVeg} onChange={(v) => set({ isVeg: v })}>Veg</Check>
        <Check checked={f.trackStock} onChange={(v) => set({ trackStock: v })}>Track stock</Check>
        <Check checked={f.active} onChange={(v) => set({ active: v })}>In use</Check>
      </div>
      <ErrorBox error={a.error} />
      <div class="row"><span class="grow" /><button class="btn" disabled={a.busy}>{item ? 'Save item' : 'Add item'}</button></div>
    </form>
  )
}

function OutletForm({ m, item, onSaved }: { m: MenuAdmin; item: ItemRow; onSaved: () => void }) {
  const ctx = useOutlet()
  const [hidden, setHidden] = useState(item.hidden)
  const [prices, setPrices] = useState(priceText(item.priceOverride))
  const [tax, setTax] = useState(item.taxOverride == null ? '' : String(item.taxOverride))
  const [kitchen, setKitchen] = useState(item.kitchenOverride ?? '')
  const a = useAction()
  const menuPrice = (k: PKey) => toText(item.prices[k] ?? item.prices.dineIn)

  const save = () => a.run(async () => {
    await api.post(`${ctx.base}/items/${item.id}/override`, {
      itemId: item.id, hidden, prices: parseOverride(prices), taxBps: tax === '' ? null : Number(tax), kitchenId: kitchen || null,
    })
    toast('Saved for this outlet')
    onSaved()
  })

  return (
    <form class="stack" onSubmit={(e) => { e.preventDefault(); void save() }}>
      <p class="note">Only for {ctx.outlet.name}. Leave a price empty to use the menu price (shown in grey).</p>
      <PriceFields value={prices} set={setPrices} hint={menuPrice} />
      <div class="grid3">
        <Field label="GST here"><Select value={tax} onValue={setTax} options={gstOptions(item.taxBps == null ? 'Same as menu (outlet default)' : `Same as menu (${pct(item.taxBps)})`)} /></Field>
        <Field label="Kitchen here"><Select value={kitchen} onValue={setKitchen} options={[['', 'Same as menu'], ...m.kitchens.map((k) => [k.id, k.name] as [string, string])]} /></Field>
      </div>
      <Check checked={hidden} onChange={setHidden}>Hide this item at this outlet</Check>
      <ErrorBox error={a.error} />
      <div class="row">
        <button type="button" class="btn ghost" onClick={() => { setPrices(priceText(undefined)); setTax(''); setKitchen(''); setHidden(false) }}>Use menu values</button>
        <span class="grow" /><button class="btn" disabled={a.busy}>Save for this outlet</button>
      </div>
    </form>
  )
}

function Sizes({ m, item, onSaved }: { m: MenuAdmin; item: ItemRow; onSaved: () => void }) {
  const variants = m.variants.filter((v) => v.itemId === item.id)
  const [sel, setSel] = useState<string | null>(null) // variant id or 'new'
  const v = sel && sel !== 'new' ? variants.find((x) => x.id === sel) : undefined
  return (
    <div class="stack">
      <p class="muted small">Sizes like Half / Full. When an item has sizes, the size price is used.</p>
      {variants.length > 0 ? (
        <table class="table">
          <thead><tr><th>Size</th><th class="right">Dine-in</th><th class="right">Here</th><th>Here</th><th /></tr></thead>
          <tbody>
            {variants.map((x) => (
              <tr key={x.id} class={'click ' + (x.active ? '' : 'off')} onClick={() => setSel(x.id)}>
                <td>{x.name}{x.nameHi && <span class="muted hi"> · {x.nameHi}</span>}</td>
                <td class="right num">{money(x.prices.dineIn)}</td>
                <td class="right num">{x.priceOverride.dineIn != null ? money(x.priceOverride.dineIn) : <span class="muted">menu</span>}</td>
                <td>{x.available ? <span class="badge ok">Available</span> : <span class="badge bad">Out</span>}</td>
                <td>{!x.active && <span class="badge bad">Off</span>}</td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : <Empty>No sizes.</Empty>}
      {!sel && <div><button class="btn ghost" onClick={() => setSel('new')}>Add size</button></div>}
      {sel && <SizeForm key={sel} item={item} v={v} onDone={() => { setSel(null); onSaved() }} onCancel={() => setSel(null)} />}
    </div>
  )
}

function SizeForm({ item, v, onDone, onCancel }: { item: ItemRow; v?: VariantRow; onDone: () => void; onCancel: () => void }) {
  const ctx = useOutlet()
  const [name, setName] = useState(v?.name ?? '')
  const [nameHi, setNameHi] = useState(v?.nameHi ?? '')
  const [sort, setSort] = useState(String(v?.sortOrder ?? 0))
  const [active, setActive] = useState(v?.active ?? true)
  const [prices, setPrices] = useState(priceText(v?.prices))
  const [available, setAvailable] = useState(v?.available ?? true)
  const [own, setOwn] = useState(priceText(v?.priceOverride))
  const a = useAction()
  const b = useAction()

  const save = () => a.run(async () => {
    await api.post(`${ctx.base}/variants`, {
      id: v?.id ?? null, itemId: item.id, name: name.trim(), nameHi: nameHi.trim(), prices: parsePrices(prices), sortOrder: int(sort, 'Order'), active,
    })
    toast(v ? 'Size saved' : 'Size added')
    onDone()
  })
  const saveHere = () => b.run(async () => {
    await api.post(`${ctx.base}/variants/${v!.id}/override`, { available, prices: parseOverride(own) })
    toast('Saved for this outlet')
    onDone()
  })

  return (
    <div class="card stack">
      <h3>{v ? `Size: ${v.name}` : 'New size'}</h3>
      <div class="grid3">
        <Field label="Name"><Input value={name} onValue={setName} maxLength={30} autoFocus /></Field>
        <Field label="Name in Hindi"><Input value={nameHi} onValue={setNameHi} maxLength={30} /></Field>
        <Field label="Order in list"><Input value={sort} onValue={setSort} inputMode="numeric" /></Field>
      </div>
      <PriceFields value={prices} set={setPrices} hint={(k) => (k === 'dineIn' ? 'Required' : 'Same as dine-in')} />
      <Check checked={active} onChange={setActive}>In use</Check>
      <ErrorBox error={a.error} />
      <div class="row"><button class="btn ghost" onClick={onCancel}>Cancel</button><span class="grow" /><button class="btn" disabled={a.busy} onClick={() => void save()}>{v ? 'Save size' : 'Add size'}</button></div>
      {v && (
        <>
          <h3>At {ctx.outlet.name}</h3>
          <PriceFields value={own} set={setOwn} hint={(k) => toText(v.prices[k] ?? v.prices.dineIn)} />
          <Check checked={available} onChange={setAvailable}>Available here</Check>
          <ErrorBox error={b.error} />
          <div class="row"><span class="grow" /><button class="btn" disabled={b.busy} onClick={() => void saveHere()}>Save for this outlet</button></div>
        </>
      )}
    </div>
  )
}

function ItemGroups({ m, item, onSaved }: { m: MenuAdmin; item: ItemRow; onSaved: () => void }) {
  const ctx = useOutlet()
  const [ids, setIds] = useState<string[]>(item.addonGroupIds)
  const a = useAction()
  const save = () => a.run(async () => {
    await api.post(`${ctx.base}/items/${item.id}/groups`, { groupIds: ids })
    toast('Add-ons saved')
    onSaved()
  })
  const groups = m.addonGroups.filter((g) => g.active || ids.includes(g.id))
  if (groups.length === 0) return <Empty>No add-on groups yet. Create them in the "Sizes & add-ons" tab.</Empty>
  return (
    <div class="stack">
      <p class="muted small">Add-on groups offered with this item (for example Extra toppings).</p>
      {groups.map((g) => (
        <Check key={g.id} checked={ids.includes(g.id)} onChange={(on) => setIds(on ? [...ids, g.id] : ids.filter((x) => x !== g.id))}>
          {g.name} <span class="muted small">({groupRule(g)})</span>
        </Check>
      ))}
      <ErrorBox error={a.error} />
      <div class="row"><span class="grow" /><button class="btn" disabled={a.busy} onClick={() => void save()}>Save add-ons</button></div>
    </div>
  )
}

function groupRule(g: AddonGroupRow) {
  if (g.minSelect === 0) return `optional, up to ${g.maxSelect}`
  return g.minSelect === g.maxSelect ? `choose ${g.minSelect}` : `choose ${g.minSelect}–${g.maxSelect}`
}

// ---------------------------------------------------------------- categories

function Categories({ m, reload }: P) {
  const ctx = useOutlet()
  const [edit, setEdit] = useState<CategoryRow | 'new' | null>(null)
  const kname = new Map(m.kitchens.map((k) => [k.id, k.name]))
  const count = (id: string) => m.items.filter((i) => i.categoryId === id).length
  return (
    <div class="card flush">
      <div class="card-head"><h2 class="grow">Categories</h2>{ctx.canEdit && <button class="btn" onClick={() => setEdit('new')}>Add category</button>}</div>
      {m.categories.length === 0 ? <Empty>No categories yet.</Empty> : (
        <table class="table">
          <thead><tr><th>Name</th><th>Kitchen section</th><th class="right">Items</th><th>Order</th><th /></tr></thead>
          <tbody>
            {m.categories.map((c) => (
              <tr key={c.id} class={(ctx.canEdit ? 'click ' : '') + (c.active ? '' : 'off')} onClick={() => ctx.canEdit && setEdit(c)}>
                <td>{c.name}{c.nameHi && <span class="muted hi"> · {c.nameHi}</span>}</td>
                <td>{c.kitchenId ? kname.get(c.kitchenId) ?? '' : <span class="muted">none</span>}</td>
                <td class="right num">{count(c.id)}</td>
                <td class="num">{c.sortOrder}</td>
                <td>{!c.active && <span class="badge bad">Off</span>}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {edit && <CategoryForm m={m} c={edit === 'new' ? undefined : edit} onClose={() => setEdit(null)} onSaved={() => { setEdit(null); reload() }} />}
    </div>
  )
}

function CategoryForm({ m, c, onClose, onSaved }: { m: MenuAdmin; c?: CategoryRow; onClose: () => void; onSaved: () => void }) {
  const ctx = useOutlet()
  const [name, setName] = useState(c?.name ?? '')
  const [nameHi, setNameHi] = useState(c?.nameHi ?? '')
  const [kitchenId, setKitchenId] = useState(c?.kitchenId ?? m.kitchens.find((k) => k.active)?.id ?? '')
  const [sort, setSort] = useState(String(c?.sortOrder ?? m.categories.length + 1))
  const [active, setActive] = useState(c?.active ?? true)
  const a = useAction()
  const save = () => a.run(async () => {
    if (c?.active && !active && !(await confirmDialog(`Switch off ${c.name}?`, <p class="muted">Its items will no longer be offered for sale.</p>, 'Switch off'))) return
    await api.post(`${ctx.base}/categories`, { id: c?.id ?? null, name: name.trim(), nameHi: nameHi.trim(), kitchenId: kitchenId || null, sortOrder: int(sort, 'Order'), active })
    toast(c ? 'Category saved' : 'Category added')
    onSaved()
  })
  return (
    <Modal title={c ? 'Edit category' : 'New category'} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button>
    </>}>
      <Field label="Name"><Input value={name} onValue={setName} maxLength={40} autoFocus onEnter={() => void save()} /></Field>
      <Field label="Name in Hindi"><Input value={nameHi} onValue={setNameHi} maxLength={40} /></Field>
      <Field label="Kitchen section" hint="Where KOTs for this category go. Kitchen sections are set up in Kitchens & printers.">
        <Select value={kitchenId} onValue={setKitchenId} options={[['', 'None'], ...m.kitchens.filter((k) => k.active || k.id === kitchenId).map((k) => [k.id, k.name] as [string, string])]} />
      </Field>
      <Field label="Order in list"><Input value={sort} onValue={setSort} inputMode="numeric" /></Field>
      <Check checked={active} onChange={setActive}>In use</Check>
      <ErrorBox error={a.error} />
    </Modal>
  )
}

// ---------------------------------------------------------------- add-on groups and options

function Addons({ m, reload }: P) {
  const ctx = useOutlet()
  const [group, setGroup] = useState<AddonGroupRow | 'new' | null>(null)
  const [opt, setOpt] = useState<{ groupId: string; o?: AddonOptionRow } | null>(null)
  return (
    <div class="stack">
      <p class="muted">Sizes are set per item: open an item in the Items tab. Here you set up add-on groups (like Extra toppings) and their options, then pick the groups on each item.</p>
      <div class="row"><span class="grow" />{ctx.canEdit && <button class="btn" onClick={() => setGroup('new')}>Add group</button>}</div>
      {m.addonGroups.length === 0 && <Empty>No add-on groups yet.</Empty>}
      {m.addonGroups.map((g) => {
        const opts = m.addons.filter((o) => o.groupId === g.id)
        return (
          <div key={g.id} class="card flush">
            <div class="card-head">
              <div class="grow"><h2>{g.name}{g.nameHi && <span class="muted hi"> · {g.nameHi}</span>}</h2><span class="small muted">{groupRule(g)}</span></div>
              {!g.active && <span class="badge bad">Off</span>}
              {ctx.canEdit && <><button class="btn ghost small" onClick={() => setGroup(g)}>Edit</button><button class="btn small" onClick={() => setOpt({ groupId: g.id })}>Add option</button></>}
            </div>
            {opts.length === 0 ? <Empty>No options in this group.</Empty> : (
              <table class="table">
                <tbody>
                  {opts.map((o) => (
                    <tr key={o.id} class={(ctx.canEdit ? 'click ' : '') + (o.active ? '' : 'off')} onClick={() => ctx.canEdit && setOpt({ groupId: g.id, o })}>
                      <td style={{ width: 24 }}><Veg veg={o.isVeg} /></td>
                      <td>{o.name}{o.nameHi && <span class="muted hi"> · {o.nameHi}</span>}</td>
                      <td class="right num">{o.price ? '+' + money(o.price) : 'Free'}</td>
                      <td style={{ width: 60 }}>{!o.active && <span class="badge bad">Off</span>}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </div>
        )
      })}
      {group && <GroupForm g={group === 'new' ? undefined : group} onClose={() => setGroup(null)} onSaved={() => { setGroup(null); reload() }} />}
      {opt && <OptionForm m={m} groupId={opt.groupId} o={opt.o} onClose={() => setOpt(null)} onSaved={() => { setOpt(null); reload() }} />}
    </div>
  )
}

function GroupForm({ g, onClose, onSaved }: { g?: AddonGroupRow; onClose: () => void; onSaved: () => void }) {
  const ctx = useOutlet()
  const [name, setName] = useState(g?.name ?? '')
  const [nameHi, setNameHi] = useState(g?.nameHi ?? '')
  const [min, setMin] = useState(String(g?.minSelect ?? 0))
  const [max, setMax] = useState(String(g?.maxSelect ?? 1))
  const [sort, setSort] = useState(String(g?.sortOrder ?? 0))
  const [active, setActive] = useState(g?.active ?? true)
  const a = useAction()
  const save = () => a.run(async () => {
    const minSelect = int(min, 'Must choose at least', 0, 20); const maxSelect = int(max, 'Can choose up to', 1, 20)
    if (minSelect > maxSelect) throw new Invalid('"At least" cannot be more than "up to".', 'कम से कम, ज़्यादा से ज़्यादा से अधिक नहीं हो सकता।')
    await api.post(`${ctx.base}/addon-groups`, { id: g?.id ?? null, name: name.trim(), nameHi: nameHi.trim(), minSelect, maxSelect, sortOrder: int(sort, 'Order'), active })
    toast('Add-on group saved')
    onSaved()
  })
  return (
    <Modal title={g ? 'Edit add-on group' : 'New add-on group'} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button><button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button>
    </>}>
      <div class="grid2">
        <Field label="Name"><Input value={name} onValue={setName} maxLength={40} autoFocus /></Field>
        <Field label="Name in Hindi"><Input value={nameHi} onValue={setNameHi} maxLength={40} /></Field>
        <Field label="Must choose at least" hint="0 = optional"><Input value={min} onValue={setMin} inputMode="numeric" /></Field>
        <Field label="Can choose up to"><Input value={max} onValue={setMax} inputMode="numeric" /></Field>
        <Field label="Order in list"><Input value={sort} onValue={setSort} inputMode="numeric" /></Field>
      </div>
      <Check checked={active} onChange={setActive}>In use</Check>
      <ErrorBox error={a.error} />
    </Modal>
  )
}

function OptionForm({ m, groupId, o, onClose, onSaved }: { m: MenuAdmin; groupId: string; o?: AddonOptionRow; onClose: () => void; onSaved: () => void }) {
  const ctx = useOutlet()
  const [gid, setGid] = useState(o?.groupId ?? groupId)
  const [name, setName] = useState(o?.name ?? '')
  const [nameHi, setNameHi] = useState(o?.nameHi ?? '')
  const [price, setPrice] = useState(o?.price ? rupees(o.price) : '')
  const [isVeg, setVeg] = useState(o?.isVeg ?? true)
  const [sort, setSort] = useState(String(o?.sortOrder ?? 0))
  const [active, setActive] = useState(o?.active ?? true)
  const a = useAction()
  const save = () => a.run(async () => {
    const p = price.trim() ? parseRupees(price) : 0
    if (p === null) throw new Invalid('Enter a valid price (0 for free).', 'सही कीमत लिखें (फ्री के लिए 0)।')
    await api.post(`${ctx.base}/addons`, { id: o?.id ?? null, groupId: gid, name: name.trim(), nameHi: nameHi.trim(), price: p, isVeg, sortOrder: int(sort, 'Order'), active })
    toast('Option saved')
    onSaved()
  })
  return (
    <Modal title={o ? 'Edit option' : 'New option'} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button><button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button>
    </>}>
      <div class="grid2">
        <Field label="Group"><Select value={gid} onValue={setGid} options={m.addonGroups.map((g) => [g.id, g.name] as [string, string])} /></Field>
        <Field label="Extra price (₹)" hint="Empty or 0 = free"><Input value={price} onValue={setPrice} inputMode="decimal" /></Field>
        <Field label="Name"><Input value={name} onValue={setName} maxLength={40} autoFocus /></Field>
        <Field label="Name in Hindi"><Input value={nameHi} onValue={setNameHi} maxLength={40} /></Field>
        <Field label="Order in list"><Input value={sort} onValue={setSort} inputMode="numeric" /></Field>
      </div>
      <div class="row"><Check checked={isVeg} onChange={setVeg}>Veg</Check><Check checked={active} onChange={setActive}>In use</Check></div>
      <ErrorBox error={a.error} />
    </Modal>
  )
}

// ---------------------------------------------------------------- CSV import and sample menu

const HEADER = 'code,name,name_hi,category,veg,dine_in,takeaway,delivery,swiggy,zomato,gst,track_stock'
const EXAMPLE = HEADER + '\nP1,Paneer Tikka,पनीर टिक्का,Starters,Y,220,,,250,250,5,N\nB1,Butter Naan,,Breads,Y,60,,,,,5,N'

function Import({ reload, empty }: { reload: () => void; empty: boolean }) {
  const ctx = useOutlet()
  const [csv, setCsv] = useState('')
  const [checked, setChecked] = useState<{ csv: string; res: MenuImportRes } | null>(null)
  const a = useAction()
  const s = useAction()
  const errors = checked?.res.rows.filter((r) => r.error) ?? []
  const ready = checked !== null && checked.csv === csv && errors.length === 0 && checked.res.rows.length > 0

  const check = () => a.run(async () => {
    if (!csv.trim()) throw new Invalid('Paste the CSV or choose a file first.', 'पहले CSV पेस्ट करें या फ़ाइल चुनें।')
    const res = await api.post<MenuImportRes>(`${ctx.base}/menu-import`, { csv, apply: false })
    setChecked({ csv, res })
  })
  const apply = () => a.run(async () => {
    const res = await api.post<MenuImportRes>(`${ctx.base}/menu-import`, { csv, apply: true })
    if (res.rows.some((r) => r.error)) { setChecked({ csv, res }); return }
    toast(`${res.added} items added`)
    setCsv(''); setChecked(null); reload()
  })
  const sample = () => s.run(async () => {
    await api.post(`${ctx.base}/sample`, { withMenu: true, tables: 0 })
    toast('Sample menu added')
    reload()
  })
  const file = (f: File | undefined) => {
    if (!f) return
    if (f.size > 2_000_000) { toast('The file is too big (2 MB at most).', 'bad'); return }
    f.text().then((t) => { setCsv(t.replace(/^﻿/, '')); setChecked(null) }, () => toast('Could not read the file.', 'bad'))
  }

  if (!ctx.canEdit) return <Empty>Only the owner or a manager can import a menu.</Empty>
  return (
    <div class="stack">
      {empty && (
        <div class="card stack">
          <h2>Start with a sample menu</h2>
          <p class="muted">Adds a few common dishes and categories that you can edit or switch off later.</p>
          <ErrorBox error={s.error} />
          <div><button class="btn ghost" disabled={s.busy} onClick={() => void sample()}>Load sample menu</button></div>
        </div>
      )}
      <div class="card stack">
        <h2>Import from a CSV file</h2>
        <p class="muted small">
          One item per line. Columns: <span class="mono">{HEADER}</span>. Prices in rupees (empty = same as dine-in); veg: Y or N;
          gst: percent like 5 (empty = outlet default); track_stock: Y or N. Missing categories are created. Codes must be new.
          Nothing is added unless every line is correct. Up to 3000 items.
        </p>
        <div class="row">
          <input type="file" accept=".csv,text/csv,text/plain" onChange={(e) => file(e.currentTarget.files?.[0])} />
          <button type="button" class="link" onClick={() => { setCsv(EXAMPLE); setChecked(null) }}>Show an example</button>
        </div>
        <textarea class="input mono" rows={10} value={csv} onInput={(e) => { setCsv(e.currentTarget.value); }} placeholder={HEADER} spellcheck={false} />
        <ErrorBox error={a.error} />
        <div class="row">
          <button class="btn ghost" disabled={a.busy} onClick={() => void check()}>Check</button>
          <button class="btn" disabled={a.busy || !ready} onClick={() => void apply()}>Add {checked?.res.rows.length ?? 0} items</button>
          {checked && checked.csv !== csv && <span class="small muted">Changed since the check: check again.</span>}
        </div>
        {checked && (
          errors.length ? <div class="err">{errors.length} line(s) need fixing. Nothing was added.</div>
            : checked.res.rows.length ? <div class="okmsg">All {checked.res.rows.length} lines are correct.</div> : null
        )}
        {checked && checked.res.rows.length > 0 && (
          <div class="scroll" style={{ maxHeight: 360 }}>
            <table class="table">
              <thead><tr><th>Line</th><th>Code</th><th>Name</th><th>Category</th><th>Problem</th></tr></thead>
              <tbody>
                {checked.res.rows.map((r) => (
                  <tr key={r.line + r.code}>
                    <td class="num">{r.line || ''}</td><td class="mono">{r.code}</td><td>{r.name}</td><td>{r.category}</td>
                    <td>{r.error ? <span class="badge bad">{r.error}</span> : <span class="badge ok">OK</span>}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>
    </div>
  )
}
