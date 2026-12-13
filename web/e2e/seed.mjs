// Seeds a demo restaurant with a realistic day of sales through the API, the way the counter and waiter phones would.
// Used for screenshots and for looking at pages with real-looking data.
import { ADMINS, PHONES, apiCall, apiLogin } from './lib.mjs'

const must = async (method, path, body, headers) => {
  const r = await apiCall(method, path, body, headers)
  if (r.status >= 300) throw new Error(`${method} ${path} -> ${r.status} ${r.text.slice(0, 200)}`)
  return r.json ?? {}
}

export async function seedShowcase() {
  const phone = PHONES.shots
  const W = await apiLogin(phone, 'Asha Verma')
  const sign = await must('POST', '/v1/signup', { businessName: 'Spice Route', city: 'Pune', ownerName: 'Asha Verma' }, W)
  const biz = sign.id, o = sign.outlets[0].id
  await must('POST', `/v1/outlets/${o}/sample`, { withMenu: true, tables: 10 }, W)
  await must('POST', `/v1/admin/outlets/${o}/plan`, { addons: 'AI,RECON,ONLINE' }, await apiLogin(ADMINS.shots, 'Admin'))

  async function device(kind, name) {
    const code = (await must('POST', `/v1/outlets/${o}/device-codes`, { kind, name }, W)).code
    return must('POST', '/v1/devices/register', { code, platform: 'android', appVersion: '3.0.0' })
  }
  const staff = async (name, role, pin) => (await must('POST', `/v1/businesses/${biz}/staff`, { name, role, pin }, W)).id
  const counter = await device('COUNTER', 'Front counter'), desk = await device('COUNTER', 'Back desk'), waiterPhone = await device('WAITER', 'Waiter phone')
  const login = async (d, id, pin) => (await must('POST', '/v1/device/login', { staffId: id, pin }, { Authorization: 'Device ' + d.token })).token
  const asDevice = async (d, name, role, pin) => ({ Authorization: 'Device ' + d.token, 'X-Staff-Session': await login(d, await staff(name, role, pin), pin) })
  const C = await asDevice(counter, 'Ravi', 'CASHIER', '2580'), D = await asDevice(desk, 'Meena', 'OWNER', '735146'), P = await asDevice(waiterPhone, 'Raju', 'WAITER', '1470')
  await must('POST', '/v1/pos/day/open', { openingCash: 200000 }, C)
  const menu = await must('GET', '/v1/pos/menu', null, C)
  const floor = await must('GET', '/v1/pos/floor', null, C)
  const items = menu.items.filter((i) => i.available && !menu.variants.some((v) => v.itemId === i.id) && !i.addonGroupIds.length)
  const pick = (n) => items[n % items.length].id
  let rid = 0; const r = () => 'seed-' + Date.now() + '-' + (++rid)
  const modes = ['CASH', 'UPI', 'CASH', 'CARD', 'UPI', 'CASH', 'UPI']
  for (let n = 0; n < 14; n++) {
    const table = floor.tables[n % floor.tables.length]
    const dine = n % 3 !== 2
    const lines = [{ itemId: pick(n), qty: 1 + (n % 3) }, { itemId: pick(n * 3 + 1), qty: 1 }, ...(n % 2 ? [{ itemId: pick(n + 5), qty: 2 }] : [])]
    const sub = await must('POST', '/v1/pos/orders/submit', dine ? { type: 'DINE_IN', tableId: table.id, lines, requestId: r() } : { type: 'TAKEAWAY', lines, requestId: r() }, dine ? P : C)
    if (n === 13) continue // one table is still running
    const pv = await must('POST', '/v1/pos/bills/preview', { orderIds: [sub.orderId] }, C)
    if (n === 6) {
      const b = await must('POST', '/v1/pos/bills', { orderIds: [sub.orderId], print: false }, C)
      await must('POST', `/v1/pos/bills/${b.id}/void`, { reason: 'Customer changed order' }, D)
      continue
    }
    const disc = n === 4 ? { kind: 'PERCENT', value: 1000 } : null
    const pv2 = disc ? await must('POST', '/v1/pos/bills/preview', { orderIds: [sub.orderId], discount: disc }, C) : pv
    await must('POST', '/v1/pos/bills/quick', { orderIds: [sub.orderId], discount: disc, discountReason: disc ? 'Regular guest' : '', payments: [{ mode: modes[n % modes.length], amount: pv2.total }], requestId: r() }, disc ? D : C)
  }
  const head = (await must('POST', `/v1/outlets/${o}/expense-heads`, { name: 'Vegetables' }, W)).id
  await must('POST', '/v1/pos/expenses', { expense: { headId: head, spentAt: Date.now(), amount: 85000, mode: 'CASH', paidTo: 'Sabzi mandi' }, requestId: r() }, C)

  // online orders: connect the Test integrator and make two pretend orders
  await must('POST', `/v1/outlets/${o}/online/channel`, { provider: 'TEST', enabled: true, autoAccept: false }, W)
  for (const p of ['zomato', 'swiggy']) await apiCall('POST', `/v1/outlets/${o}/online/test-order`, { platform: p }, W)
  // a payout file
  const rows = ['Order ID,Order Date,Net Payout,Commission', ...Array.from({ length: 60 }, (_, i) => `ZOM-${1000 + i},2026-12-01,${180 + (i * 7) % 300}.00,${(i * 3) % 40}.00`)]
  await fetch(`${process.env.E2E_API || 'http://localhost:8080'}/v1/outlets/${o}/payout-files?platform=ZOMATO&name=zomato-week-48.csv`, { method: 'POST', headers: { ...W, 'X-Tellex': '1', 'Content-Type': 'text/csv' }, body: rows.join('\n') })
  // codes for the browser screens
  const code = async (kind, name) => (await must('POST', `/v1/outlets/${o}/device-codes`, { kind, name }, W)).code
  return { phone, biz, outlet: o, codes: { counter: await code('POS_WEB', 'Counter PC'), kitchen: await code('KITCHEN', 'Kitchen TV'), display: await code('DISPLAY', 'Order board') }, pin: { cashier: ['Ravi', '2580'] } }
}
