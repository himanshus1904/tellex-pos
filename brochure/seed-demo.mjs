// Builds the brochure's demo restaurant ("Spice Route", Pune; every name and number made up) on the demo stack:
// set-up, four weeks of trading days (each opened, billed and closed through the real API, then moved back in time
// in the DEMO database only), today's service, customers with dues, expenses, stock, and online test orders.
//   node brochure/stack.mjs reset && node brochure/stack.mjs start && node brochure/seed-demo.mjs
import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { lib, login, must } from './demo.mjs'
const { PHONES, ADMINS, apiCall } = lib
const here = path.dirname(fileURLToPath(import.meta.url))
const PSQL = '/opt/homebrew/opt/postgresql@16/bin/psql'
const sql = (q) => { const r = spawnSync(PSQL, ['-h', 'localhost', '-p', '55432', '-U', 'postgres', '-d', 'tellex_demo', '-At', '-v', 'ON_ERROR_STOP=1', '-c', q], { encoding: 'utf8' }); if (r.status !== 0) throw new Error('sql: ' + r.stderr); return r.stdout.trim() }
const DAYS = Number(process.env.DEMO_DAYS || 28)
let n = 0; const rid = () => 'demo-' + Date.now() + '-' + (++n)
let seedN = 7; const rnd = () => { seedN = (seedN * 1664525 + 1013904223) % 4294967296; return seedN / 4294967296 }   // the same history every time
const pickOf = (a) => a[Math.floor(rnd() * a.length)]

const W = await login(PHONES.shots, 'Asha Verma')
const sign = await must('POST', '/v1/signup', { businessName: 'Spice Route', city: 'Pune', ownerName: 'Asha Verma' }, W)
const biz = sign.id, o = sign.outlets[0].id
await must('POST', `/v1/outlets/${o}/sample`, { withMenu: true, tables: 10 }, W)
await must('POST', `/v1/admin/outlets/${o}/plan`, { addons: 'AI,RECON,ONLINE' }, await login(ADMINS.shots, 'Admin'))

// ---- restaurant details (all made up)
await must('PUT', `/v1/outlets/${o}/profile`, {
  ...(await must('GET', `/v1/outlets/${o}/profile`, null, W)), name: 'Spice Route', address: 'Shop 4, Baner Road, Pune 411045', phone: '9876543200', email: 'hello@spiceroute.example',
  gstin: '27ABCDE1234F1Z0', fssai: '11522999000123', stateName: 'Maharashtra', billFooter: 'Thank you! Visit again.', upiId: 'spiceroute@okbank', upiName: 'Spice Route', printUpiQr: true, setupDone: true,
}, W)

// ---- a bigger menu: 18 more items by CSV (new categories included), then variants and add-ons
const csv = ['code,name,name_hi,category,veg,dine_in,takeaway,delivery,swiggy,zomato,gst,track_stock',
  '23,Paneer Kolhapuri,पनीर कोल्हापुरी,Main Course,Y,260,260,270,290,290,5,',
  '24,Mutton Rogan Josh,मटन रोगन जोश,Main Course,N,340,340,350,370,370,5,',
  '25,Egg Curry,एग करी,Main Course,N,190,190,200,220,220,5,',
  '26,Mix Veg,मिक्स वेज,Main Course,Y,200,200,210,230,230,5,',
  '27,Hyderabadi Veg Biryani,हैदराबादी वेज बिरयानी,Rice,Y,240,240,250,270,270,5,',
  '28,Mutton Biryani,मटन बिरयानी,Rice,N,360,360,370,390,390,5,',
  '29,Curd Rice,कर्ड राइस,Rice,Y,120,120,130,150,150,5,',
  '30,Missi Roti,मिस्सी रोटी,Breads,Y,40,40,40,50,50,5,',
  '31,Cheese Naan,चीज़ नान,Breads,Y,90,90,90,110,110,5,',
  '32,Pani Puri,पानी पूरी,Chaat & Snacks,Y,70,70,80,90,90,5,',
  '33,Samosa Chaat,समोसा चाट,Chaat & Snacks,Y,90,90,100,110,110,5,',
  '34,Dahi Puri,दही पूरी,Chaat & Snacks,Y,80,80,90,100,100,5,',
  '35,Cold Coffee,कोल्ड कॉफ़ी,Beverages,Y,120,120,130,150,150,5,Y',
  '36,Mango Shake,मैंगो शेक,Beverages,Y,130,130,140,160,160,5,Y',
  '37,Masala Soda,मसाला सोडा,Beverages,Y,60,60,60,80,80,5,Y',
  '38,Rasmalai,रसमलाई,Desserts,Y,110,110,120,140,140,5,',
  '39,Gajar Halwa,गाजर हलवा,Desserts,Y,120,120,130,150,150,5,',
  '40,Brownie with Ice Cream,ब्राउनी विद आइसक्रीम,Desserts,Y,160,160,170,190,190,5,Y'].join('\n')
const imp = await must('POST', `/v1/outlets/${o}/menu-import`, { csv, apply: true }, W)
console.log('menu import', imp.imported ?? imp.count ?? JSON.stringify(imp).slice(0, 80))
let menu = await must('GET', `/v1/outlets/${o}/menu`, null, W)
const kitchens = menu.kitchens
const kByName = (re) => kitchens.find((k) => re.test(k.name))?.id ?? null
const catKitchen = { Starters: /tandoor|starter|grill/i, 'Chaat & Snacks': /starter|cold|snack|chaat/i, Beverages: /bar|beverage|drink/i, Desserts: /dessert|cold/i }
for (const c of menu.categories.filter((x) => !x.kitchenId)) {
  const k = kByName(catKitchen[c.name] ?? /main|kitchen/i) ?? kitchens[0]?.id ?? null
  await must('POST', `/v1/outlets/${o}/categories`, { id: c.id, name: c.name, nameHi: c.nameHi || (c.name === 'Chaat & Snacks' ? 'चाट और स्नैक्स' : ''), kitchenId: k, sortOrder: c.sortOrder, active: c.active }, W)
}
menu = await must('GET', `/v1/outlets/${o}/menu`, null, W)
const item = (code) => menu.items.find((i) => i.code === String(code))
// sizes for two biryanis, an add-on group for naan and a shake
for (const [code, half, full] of [[16, 17000, 28000], [28, 20000, 36000]]) {
  const it = item(code)
  await must('POST', `/v1/outlets/${o}/variants`, { itemId: it.id, name: 'Half', nameHi: 'हाफ', prices: { dineIn: half }, sortOrder: 1 }, W)
  await must('POST', `/v1/outlets/${o}/variants`, { itemId: it.id, name: 'Full', nameHi: 'फुल', prices: { dineIn: full }, sortOrder: 2 }, W)
}
const grp = await must('POST', `/v1/outlets/${o}/addon-groups`, { name: 'Extras', nameHi: 'एक्स्ट्रा', minSelect: 0, maxSelect: 2, sortOrder: 1 }, W)
for (const [nm, hi, p] of [['Extra cheese', 'एक्स्ट्रा चीज़', 3000], ['Extra butter', 'एक्स्ट्रा बटर', 2000], ['Less spicy', 'कम तीखा', 0]]) await must('POST', `/v1/outlets/${o}/addons`, { groupId: grp.id, name: nm, nameHi: hi, price: p, isVeg: true }, W)
for (const code of [11, 31, 36]) await must('POST', `/v1/outlets/${o}/items/${item(code).id}/groups`, { groupIds: [grp.id] }, W)
// stock tracking on the drinks and the brownie
for (const code of [19, 35, 36, 37, 40]) {
  const it = item(code)
  await must('POST', `/v1/outlets/${o}/items`, { id: it.id, code: it.code, name: it.name, nameHi: it.nameHi, categoryId: it.categoryId, kitchenId: it.kitchenId, isVeg: it.isVeg, taxBps: it.taxBps, prices: it.prices, trackStock: true, lowStockAlert: 10, sortOrder: it.sortOrder, active: true }, W)
  await must('POST', `/v1/outlets/${o}/stock`, { itemId: it.id, qty: code === 40 ? 14 : 80, type: 'IN', reason: '' }, W)
}
menu = await must('GET', `/v1/outlets/${o}/menu`, null, W)

// ---- devices and staff
async function device(kind, name) {
  const code = (await must('POST', `/v1/outlets/${o}/device-codes`, { kind, name }, W)).code
  return must('POST', '/v1/devices/register', { code, platform: 'android', appVersion: '3.0.1' })
}
const staff = async (name, role, pin) => (await must('POST', `/v1/businesses/${biz}/staff`, { name, role, pin }, W)).id
const counter = await device('COUNTER', 'Front counter'), desk = await device('COUNTER', 'Back desk'), waiterPhone = await device('WAITER', 'Waiter phone')
const dlogin = async (d, id, pin) => (await must('POST', '/v1/device/login', { staffId: id, pin }, { Authorization: 'Device ' + d.token })).token
const asDevice = async (d, name, role, pin) => ({ Authorization: 'Device ' + d.token, 'X-Staff-Session': await dlogin(d, await staff(name, role, pin), pin) })
const C = await asDevice(counter, 'Ravi', 'CASHIER', '2580'), D = await asDevice(desk, 'Meena', 'OWNER', '735146'), P = await asDevice(waiterPhone, 'Raju', 'WAITER', '1470')
await staff('Sunita', 'ADMIN', '4821')

// ---- customers (the 98765 4321x numbers are the usual dummy numbers)
const custs = []
for (const [name, phone, credit, limit] of [['Rohan Mehta', '9876543210', true, 500000], ['Priya Nair', '9876543211', true, 300000], ['Kulkarni Associates', '9876543212', true, 1000000], ['Sameer Khan', '9876543213', false, 0], ['Anita Deshmukh', '9876543214', false, 0], ['Vikram Joshi', '9876543215', true, 200000]]) {
  const r = await must('POST', `/v1/outlets/${o}/customers`, { name, phone, address: '', gstin: name.includes('Associates') ? '27AAAAA0000A1Z2' : '', isCredit: credit, creditLimit: limit, consent: true, optOut: false, active: true }, W)
  custs.push({ id: r.id, name, credit })
}
const credits = custs.filter((c) => c.credit)

// ---- trading days, oldest first so bill numbers rise with the dates
const items = menu.items.filter((i) => i.available && i.active && !menu.variants.some((v) => v.itemId === i.id) && !(i.addonGroupIds ?? []).length && !i.trackStock)
const floor = await must('GET', '/v1/pos/floor', null, C)
const SKIP = "'accounts','sessions','staff_sessions','devices','device_codes','otp_requests','invites','businesses','outlets','customers','staff','menu_items','msg_blocked','msg_inbound','msg_outbox','live_tickets'"
function shiftSince(t0, days) {
  // everything the day wrote (orders, bills, payments, kitchen tickets, ledger, audit ...) moves back by whole days; only the demo database
  sql(`SET session_replication_role = replica; DO $$ DECLARE r record; cols text; BEGIN
    FOR r IN SELECT table_name, (array_agg(column_name ORDER BY ordinal_position))[1] AS first_col FROM information_schema.columns
             WHERE table_schema='public' AND data_type LIKE 'timestamp%' AND table_name NOT IN (${SKIP}) GROUP BY table_name LOOP
      SELECT string_agg(format('%I = %I - interval ''${days} days''', column_name, column_name), ', ') INTO cols FROM information_schema.columns
        WHERE table_schema='public' AND table_name=r.table_name AND data_type LIKE 'timestamp%';
      EXECUTE format('UPDATE %I SET %s WHERE %I >= %L', r.table_name, cols, CASE WHEN EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='public' AND table_name=r.table_name AND column_name='created_at') THEN 'created_at' ELSE r.first_col END, '${t0}'::timestamptz);
    END LOOP; END $$;`)
}
async function service(devHeaders, billers, count, { void: voidOne, today } = {}) {
  let cash = 0, run = null
  for (let i = 0; i < count; i++) {
    const table = floor.tables[Math.floor(rnd() * floor.tables.length)]
    const dine = rnd() < 0.62
    const lines = Array.from({ length: 1 + Math.floor(rnd() * 3) }, () => ({ itemId: pickOf(items).id, qty: 1 + Math.floor(rnd() * 3) }))
    const sub = await must('POST', '/v1/pos/orders/submit', dine ? { type: 'DINE_IN', tableId: table.id, lines, requestId: rid() } : { type: 'TAKEAWAY', lines, requestId: rid() }, dine ? P : C)
    if (today && i === count - 1) { run = sub; continue }          // the last table is still eating
    const pv = await must('POST', '/v1/pos/bills/preview', { orderIds: [sub.orderId] }, C)
    if (voidOne && i === 2) { const b = await must('POST', '/v1/pos/bills', { orderIds: [sub.orderId], print: false }, C); await must('POST', `/v1/pos/bills/${b.id}/void`, { reason: 'Customer changed order' }, D); continue }
    const disc = rnd() < 0.07 ? { kind: 'PERCENT', value: 1000 } : null
    const pv2 = disc ? await must('POST', '/v1/pos/bills/preview', { orderIds: [sub.orderId], discount: disc }, C) : pv
    const roll = rnd()
    const mode = roll < 0.36 ? 'CASH' : roll < 0.84 ? 'UPI' : 'CARD'
    let payments = [{ mode, amount: pv2.total }]
    if (rnd() < 0.06 && credits.length) payments = [{ mode: 'CREDIT', amount: pv2.total, customerId: pickOf(credits).id }]
    else if (rnd() < 0.05 && pv2.total > 20000) payments = [{ mode: 'UPI', amount: Math.floor(pv2.total / 2) }, { mode: 'CASH', amount: pv2.total - Math.floor(pv2.total / 2) }]
    for (const p of payments) if (p.mode === 'CASH') cash += p.amount
    await must('POST', '/v1/pos/bills/quick', { orderIds: [sub.orderId], discount: disc, discountReason: disc ? 'Regular guest' : '', payments, requestId: rid() }, disc || payments[0].mode === 'CREDIT' ? D : C)   // a manager approves credit and discounts
  }
  return { cash, run }
}
console.log(`trading days: ${DAYS}`)
for (let d = DAYS; d >= 1; d--) {
  const t0 = sql('select now()')
  const dow = (new Date(Date.now() - d * 86400000)).getDay()
  const count = Math.round((dow === 5 || dow === 6 || dow === 0 ? 16 : 9) + rnd() * 4)
  await must('POST', '/v1/pos/day/open', { openingCash: 200000 }, C)
  const { cash } = await service(C, C, count, { void: d % 6 === 0 })
  const variance = d % 9 === 0 ? -5000 : d % 13 === 0 ? 2000 : 0
  await must('POST', '/v1/pos/day/close', { countedCash: 200000 + cash + variance, note: variance ? 'Small difference counted' : '' }, D)
  shiftSince(t0, d)
  if (d % 7 === 0) console.log('  ...', d, 'days back done')
}

// ---- today: day open, a morning of bills, one table still running, a kitchen ticket waiting
await must('POST', '/v1/pos/day/open', { openingCash: 200000 }, C)
const t = await service(C, C, 15, { void: true, today: true })

// ---- customers pay some dues, one wallet top-up
for (const c of credits.slice(0, 2)) {
  const list = await must('GET', `/v1/outlets/${o}/customers`, null, W)
  const row = (list.customers ?? list).find((x) => x.id === c.id)
  if (row && row.outstanding > 0) await must('POST', `/v1/outlets/${o}/customers/${c.id}/receive`, { amount: Math.floor(row.outstanding / 2), mode: 'UPI', reference: '', requestId: rid() }, W).catch((e) => console.log('receive:', e.message.slice(0, 120)))
}
await must('POST', `/v1/outlets/${o}/customers/${custs[3].id}/topup`, { amount: 100000, mode: 'UPI', reference: '', requestId: rid() }, W).catch((e) => console.log('topup:', e.message.slice(0, 120)))

// ---- expenses over the last weeks (spent dates are set straight through the API)
const heads = {}
for (const name of ['Vegetables', 'Gas cylinders', 'Staff salary', 'Packaging', 'Electricity']) heads[name] = (await must('POST', `/v1/outlets/${o}/expense-heads`, { name }, W)).id
const exp = [['Vegetables', 1, 640000, 'CASH', 'Sabzi mandi'], ['Vegetables', 3, 520000, 'CASH', 'Sabzi mandi'], ['Gas cylinders', 4, 360000, 'UPI', 'Bharat Gas'], ['Packaging', 6, 180000, 'UPI', 'Pack Well'], ['Vegetables', 8, 590000, 'CASH', 'Sabzi mandi'],
  ['Staff salary', 12, 4800000, 'UPI', 'Kitchen & floor staff'], ['Electricity', 15, 920000, 'UPI', 'MSEDCL'], ['Gas cylinders', 18, 360000, 'UPI', 'Bharat Gas'], ['Vegetables', 20, 610000, 'CASH', 'Sabzi mandi'], ['Packaging', 24, 210000, 'UPI', 'Pack Well']]
for (const [h, back, amount, mode, to] of exp) await must('POST', '/v1/pos/expenses', { expense: { headId: heads[h], spentAt: Date.now() - back * 86400000, amount, mode, paidTo: to }, requestId: rid() }, C)

// ---- online orders: Test integrator, a few finished and two waiting
await must('POST', `/v1/outlets/${o}/online/channel`, { provider: 'TEST', enabled: true, autoAccept: false }, W)
for (let k = 0; k < 6; k++) await apiCall('POST', `/v1/outlets/${o}/online/test-order`, { platform: k % 2 ? 'swiggy' : 'zomato' }, W)

fs.writeFileSync(path.join(here, '.run', 'seed.json'), JSON.stringify({ biz, outlet: o, running: t.run?.orderId ?? null, pin: { cashier: ['Ravi', '2580'], owner: ['Meena', '735146'], waiter: ['Raju', '1470'] } }))
console.log('demo restaurant ready:', o)
