// One order on the browser counter: pick items (with size and add-ons), send them to the kitchen (KOT), see what was
// sent and its print status, cancel items, then bill. Prices shown here are a preview; the server prices the bill.

import { useMemo, useRef, useState } from 'preact/hooks'
import { api, requestId } from '../../api'
import { money } from '../../format'
import { useLive } from '../../live'
import type { OrderDto, OrderItem, Prices, SellAddon, SellItem, SellMenu, SellVariant } from '../../types'
import { act, ErrorBox, Field, Input, Modal, toast, useAction, useLoad, Veg } from '../../ui/kit'
import { useDevice, withApproval } from './device'
import { PayFlow } from './Pay'

export const TYPE_LABEL: Record<string, string> = {
  DINE_IN: 'Dine-in', TAKEAWAY: 'Takeaway', DELIVERY: 'Delivery', SWIGGY: 'Swiggy', ZOMATO: 'Zomato', EXPRESS: 'Express',
}

/** Same rule as the server (core/PriceSet.forType). */
export function priceFor(p: Prices, type: string): number {
  switch (type) {
    case 'TAKEAWAY': return p.takeaway ?? p.dineIn
    case 'DELIVERY': return p.delivery ?? p.takeaway ?? p.dineIn
    case 'SWIGGY': return p.swiggy ?? p.delivery ?? p.dineIn
    case 'ZOMATO': return p.zomato ?? p.delivery ?? p.dineIn
    default: return p.dineIn
  }
}

interface CartLine { key: number; item: SellItem; variant: SellVariant | null; addons: SellAddon[]; qty: number; note: string }

export function OrderScreen({ menu, type, tableId, tableName, orderId: startId, onClose }: {
  menu: SellMenu; type: string; tableId: string | null; tableName: string | null; orderId: string | null; onClose: () => void
}) {
  const d = useDevice()
  const [orderId, setOrderId] = useState(startId)
  const order = useLoad(() => orderId ? api.get<OrderDto>(`/v1/pos/orders/${orderId}`) : Promise.resolve(null), [orderId])
  useLive('/v1/live', ['floor', 'kitchen', 'print', 'bills'], () => { if (orderId) order.reload() })
  const [cat, setCat] = useState(menu.categories[0]?.id ?? '')
  const [q, setQ] = useState('')
  const [cart, setCart] = useState<CartLine[]>([])
  const [choose, setChoose] = useState<SellItem | null>(null)
  const [cancelItem, setCancelItem] = useState<OrderItem | null>(null)
  const [paying, setPaying] = useState(false)
  const nextKey = useRef(1)
  // one id per batch of lines: a retry after a network error sends the same id and the server makes no second KOT
  const pendingId = useRef<string | null>(null)
  const send = useAction()

  const items = useMemo(() => {
    const n = q.trim().toLowerCase()
    return menu.items.filter((i) => n ? i.name.toLowerCase().includes(n) || i.code.toLowerCase() === n || i.nameHi.includes(q.trim()) : i.categoryId === cat)
  }, [menu, cat, q])

  const add = (item: SellItem, variant: SellVariant | null, addons: SellAddon[], qty = 1) => {
    pendingId.current = null
    setCart((c) => {
      const same = c.find((l) => l.item.id === item.id && l.variant?.id === (variant?.id ?? undefined) && sameAddons(l.addons, addons) && !l.note)
      if (same) return c.map((l) => l === same ? { ...l, qty: Math.min(999, l.qty + qty) } : l)
      return [...c, { key: nextKey.current++, item, variant, addons, qty, note: '' }]
    })
  }
  const tap = (item: SellItem) => {
    if (!item.available) { toast(item.name + ' is out of stock', 'bad'); return }
    const hasVariants = menu.variants.some((v) => v.itemId === item.id)
    if (hasVariants || item.addonGroupIds.length) setChoose(item)
    else add(item, null, [])
  }
  const setQty = (l: CartLine, qty: number) => { pendingId.current = null; setCart((c) => qty <= 0 ? c.filter((x) => x !== l) : c.map((x) => x === l ? { ...x, qty: Math.min(999, qty) } : x)) }
  const unit = (l: CartLine) => priceFor(l.variant?.prices ?? l.item.prices, type) + l.addons.reduce((s, a) => s + a.price, 0)
  const cartTotal = cart.reduce((s, l) => s + unit(l) * l.qty, 0)

  const sendKot = () => send.run(async () => {
    pendingId.current ??= requestId()
    const r = await api.post<{ orderId: string; kotIds: string[]; repeated: boolean }>('/v1/pos/orders/submit', {
      type, tableId, orderId, requestId: pendingId.current,
      lines: cart.map((l) => ({ itemId: l.item.id, qty: l.qty, note: l.note.trim(), variantId: l.variant?.id ?? null, addonIds: l.addons.map((a) => a.id) })),
    })
    pendingId.current = null
    setCart([])
    if (r.orderId !== orderId) setOrderId(r.orderId)
    else order.reload()
    return r
  }, 'Sent to kitchen')

  const o = order.data
  const sentTotal = o ? o.items.filter((i) => i.status !== 'CANCELLED' && !i.isNc).reduce((s, i) => s + i.qty * (i.unitPrice + i.addons.reduce((a, x) => a + x.price, 0)), 0) : 0
  const billed = !!o?.order.billId

  return (
    <div class="order-pane">
      <div class="cats" role="tablist" aria-label="Categories">
        {menu.categories.map((c) => <button key={c.id} class={c.id === cat && !q ? 'on' : ''} onClick={() => { setCat(c.id); setQ('') }}>{c.name}</button>)}
      </div>
      <div class="items">
        <div class="row">
          <Input value={q} onValue={setQ} placeholder="Search item or code" class="grow" />
          <button class="btn ghost" onClick={onClose}>← Tables</button>
        </div>
        <div class="item-grid">
          {items.map((i) => (
            <button key={i.id} data-testid="menu-item" class={'item' + (i.available ? '' : ' out')} onClick={() => tap(i)}>
              <div class="row" style={{ gap: 6, flexWrap: 'nowrap' }}><Veg veg={i.isVeg} /><b class="grow">{i.name}</b></div>
              {i.nameHi && <span class="small muted hi">{i.nameHi}</span>}
              <span class="p num">{money(priceFor(i.prices, type))}{i.trackStock ? <span class="small muted"> · {i.stockQty} left</span> : null}</span>
            </button>
          ))}
          {items.length === 0 && <p class="muted">No items here.</p>}
        </div>
      </div>
      <div class="cart">
        <div class="card-head">
          <h2 class="grow">{tableName ? 'Table ' + tableName : TYPE_LABEL[type] ?? type}{o ? ' · #' + o.order.no : ''}</h2>
          {o && <span class="badge grey">{o.order.waiter}</span>}
        </div>
        <div class="cart-lines">
          {o?.items.map((i) => (
            <div key={i.id} class={'cart-line sent' + (i.status === 'CANCELLED' ? ' gone' : '')}>
              <div class="grow">
                <div>{i.qty} × {i.name}{i.variant ? ' (' + i.variant + ')' : ''}{i.isNc ? ' · NC' : ''}</div>
                {i.addons.length > 0 && <div class="small muted">+ {i.addons.map((a) => a.name).join(', ')}</div>}
                {i.note && <div class="small" style={{ color: 'var(--run)' }}>{i.note}</div>}
                <div class="small muted">KOT {i.kotNo ?? '—'}{i.status === 'CANCELLED' && i.cancelReason ? ' · ' + i.cancelReason : ''}</div>
              </div>
              {i.status !== 'CANCELLED' && !billed && <button class="link danger small" onClick={() => setCancelItem(i)}>Cancel</button>}
            </div>
          ))}
          {o && o.kots.some((k) => k.print && k.print !== 'PRINTED') && (
            <div class="warn small" style={{ margin: 8 }}>
              {o.kots.filter((k) => k.print && k.print !== 'PRINTED').map((k) => (
                <div key={k.id} class="row">
                  <span class="grow">KOT {k.no} ({k.kitchen}): {k.printLate ? 'printer offline' : k.print === 'NO_PRINTER' ? 'no printer set' : k.print?.toLowerCase()}</span>
                  <button class="link small" onClick={() => void act(() => api.post(`/v1/pos/kots/${k.id}/reprint`), 'Sent again').then(order.reload)}>Print again</button>
                </div>
              ))}
            </div>
          )}
          {cart.map((l) => (
            <div key={l.key} class="cart-line">
              <div class="grow">
                <div>{l.item.name}{l.variant ? ' (' + l.variant.name + ')' : ''}</div>
                {l.addons.length > 0 && <div class="small muted">+ {l.addons.map((a) => a.name).join(', ')}</div>}
                <input class="input small" style={{ minHeight: 28, padding: '2px 8px', marginTop: 4 }} placeholder="Note for kitchen" value={l.note} maxLength={100}
                  onInput={(e) => { const v = e.currentTarget.value; pendingId.current = null; setCart((c) => c.map((x) => x === l ? { ...x, note: v } : x)) }} />
              </div>
              <div class="stack" style={{ gap: 4, alignItems: 'flex-end' }}>
                <div class="qty"><button onClick={() => setQty(l, l.qty - 1)} aria-label="Less">−</button><span>{l.qty}</span><button onClick={() => setQty(l, l.qty + 1)} aria-label="More">+</button></div>
                <span class="small num">{money(unit(l) * l.qty)}</span>
              </div>
            </div>
          ))}
          {!o && cart.length === 0 && <p class="muted cart-empty">Tap items to add them.</p>}
        </div>
        <div class="cart-foot">
          <ErrorBox error={send.error ?? order.error} />
          <div class="sum"><span>Sent</span><span class="num">{money(sentTotal)}</span></div>
          {cart.length > 0 && <div class="sum"><span>New</span><span class="num">{money(cartTotal)}</span></div>}
          <div class="row">
            <button class="btn big grow" disabled={cart.length === 0 || send.busy || billed} onClick={() => void sendKot()}>{send.busy ? 'Sending…' : 'Send KOT'}</button>
            {d.can('BILL_AND_PAY') && <button class="btn ok big grow" disabled={!o || cart.length > 0 || send.busy} onClick={() => setPaying(true)}>{billed ? 'Pay' : 'Bill'}</button>}
          </div>
          {o && !billed && o.items.every((i) => i.status === 'CANCELLED') && <CancelOrder order={o} onDone={onClose} />}
        </div>
      </div>
      {choose && <ChooseModal menu={menu} item={choose} type={type} onClose={() => setChoose(null)} onAdd={(v, a, n) => { add(choose, v, a, n); setChoose(null) }} />}
      {cancelItem && <CancelItemModal item={cancelItem} onClose={() => setCancelItem(null)} onDone={() => { setCancelItem(null); order.reload() }} />}
      {paying && o && <PayFlow order={o} onClose={() => { setPaying(false); order.reload() }} onPaid={() => { setPaying(false); onClose() }} />}
    </div>
  )
}

const sameAddons = (a: SellAddon[], b: SellAddon[]) => a.length === b.length && a.every((x) => b.some((y) => y.id === x.id))

function ChooseModal({ menu, item, type, onClose, onAdd }: {
  menu: SellMenu; item: SellItem; type: string; onClose: () => void; onAdd: (v: SellVariant | null, a: SellAddon[], qty: number) => void
}) {
  const variants = menu.variants.filter((v) => v.itemId === item.id)
  const groups = menu.addonGroups.filter((g) => item.addonGroupIds.includes(g.id))
  const [variant, setVariant] = useState<SellVariant | null>(variants.find((v) => v.available) ?? null)
  const [picked, setPicked] = useState<SellAddon[]>([])
  const [qty, setQty] = useState(1)
  const problem = groups.map((g) => {
    const n = picked.filter((a) => a.groupId === g.id).length
    if (n < g.minSelect) return `Choose at least ${g.minSelect} in ${g.name}`
    if (g.maxSelect > 0 && n > g.maxSelect) return `Choose at most ${g.maxSelect} in ${g.name}`
    return null
  }).find(Boolean) ?? (variants.length && !variant ? 'Choose a size' : null)
  const toggle = (a: SellAddon, max: number) => {
    const on = picked.some((x) => x.id === a.id)
    if (on) setPicked(picked.filter((x) => x.id !== a.id))
    else if (max === 1) setPicked([...picked.filter((x) => x.groupId !== a.groupId), a])
    else setPicked([...picked, a])
  }
  const price = priceFor(variant?.prices ?? item.prices, type) + picked.reduce((s, a) => s + a.price, 0)
  return (
    <Modal title={item.name} onClose={onClose} foot={<>
      <div class="qty"><button onClick={() => setQty(Math.max(1, qty - 1))}>−</button><span>{qty}</span><button onClick={() => setQty(Math.min(999, qty + 1))}>+</button></div>
      <span class="grow" />
      <button class="btn" disabled={!!problem} onClick={() => onAdd(variant, picked, qty)}>Add · {money(price * qty)}</button>
    </>}>
      {variants.length > 0 && (
        <div class="field"><span>Size</span><div class="pill-row">{variants.map((v) =>
          <button key={v.id} class={'pill' + (variant?.id === v.id ? ' on' : '')} disabled={!v.available} onClick={() => setVariant(v)}>{v.name} · {money(priceFor(v.prices, type))}</button>)}</div></div>
      )}
      {groups.map((g) => (
        <div class="field" key={g.id}>
          <span>{g.name} {g.minSelect > 0 ? '(required)' : ''}{g.maxSelect > 1 ? ` · up to ${g.maxSelect}` : ''}</span>
          <div class="pill-row">{menu.addons.filter((a) => a.groupId === g.id).map((a) =>
            <button key={a.id} class={'pill' + (picked.some((x) => x.id === a.id) ? ' on' : '')} onClick={() => toggle(a, g.maxSelect)}>{a.name}{a.price ? ' +' + money(a.price) : ''}</button>)}</div>
        </div>
      ))}
      {problem && <p class="small muted">{problem}</p>}
    </Modal>
  )
}

function CancelItemModal({ item, onClose, onDone }: { item: OrderItem; onClose: () => void; onDone: () => void }) {
  const [qty, setQty] = useState(item.qty)
  const [reason, setReason] = useState('')
  const a = useAction()
  const go = () => a.run(async () => {
    const r = await withApproval((approval) => api.post(`/v1/pos/items/${item.id}/cancel`, { qty, reason: reason.trim(), approval }))
    if (r) { toast('Cancelled'); onDone() }
  })
  return (
    <Modal title={`Cancel ${item.name}`} onClose={onClose} foot={<><button class="btn ghost" onClick={onClose}>Back</button><button class="btn danger" disabled={a.busy || !reason.trim()} onClick={() => void go()}>Cancel item</button></>}>
      {item.qty > 1 && <div class="field"><span>How many</span><div class="qty"><button onClick={() => setQty(Math.max(1, qty - 1))}>−</button><span>{qty}</span><button onClick={() => setQty(Math.min(item.qty, qty + 1))}>+</button></div></div>}
      <Field label="Reason" hint="The kitchen gets a cancel slip."><Input value={reason} onValue={setReason} maxLength={100} autoFocus /></Field>
      <ErrorBox error={a.error} />
    </Modal>
  )
}

function CancelOrder({ order, onDone }: { order: OrderDto; onDone: () => void }) {
  const [open, setOpen] = useState(false)
  const [reason, setReason] = useState('')
  const a = useAction()
  const go = () => a.run(async () => {
    const r = await withApproval((approval) => api.post(`/v1/pos/orders/${order.order.id}/cancel`, { reason: reason.trim(), approval, version: order.order.version }))
    if (r) { toast('Order cancelled'); onDone() }
  })
  if (!open) return <button class="link danger" onClick={() => setOpen(true)}>Cancel this order (free the table)</button>
  return (
    <div class="stack">
      <Field label="Why is the order cancelled?"><Input value={reason} onValue={setReason} maxLength={100} autoFocus /></Field>
      <ErrorBox error={a.error} />
      <div class="row"><button class="btn ghost small" onClick={() => setOpen(false)}>Back</button><button class="btn danger small" disabled={a.busy || !reason.trim()} onClick={() => void go()}>Cancel order</button></div>
    </div>
  )
}

