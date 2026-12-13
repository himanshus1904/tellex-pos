// Money → Zomato & Swiggy payouts. Each platform pays in cycles: this page shows, per cycle, what the orders were worth,
// what the platform should deduct (from the outlet's own rate card) and what arrived. Recording a payout posts its journal;
// a wrong one is cancelled (reversed), never deleted. The payout file check (add-on) reads the platform's own statement.

import { useState } from 'preact/hooks'
import { api, download, qs, requestId } from '../../api'
import { date, dateTime, money, parsePct, pct, rupees } from '../../format'
import type { CycleCfg, CycleOrder, PayoutFile, PayoutFileDetail, PayoutReceipt, PayoutSetup, RateCard, ReconIssue, SettleCycle } from '../../types'
import { act, Check, confirmDialog, Empty, ErrorBox, Field, Input, Invalid, Loaded, Modal, MoneyInput, PageHead, Select, Tabs, toast, useAction, useLoad } from '../../ui/kit'
import { useOutlet } from '../Console'

type Tab = 'cycles' | 'payouts' | 'setup' | 'check'
const PLATFORMS: [string, string][] = [['ZOMATO', 'Zomato'], ['SWIGGY', 'Swiggy']]
const pName = (p: string) => (p === 'SWIGGY' ? 'Swiggy' : 'Zomato')
const DAYS: [string, string][] = [['1', 'Monday'], ['2', 'Tuesday'], ['3', 'Wednesday'], ['4', 'Thursday'], ['5', 'Friday'], ['6', 'Saturday'], ['7', 'Sunday']]
const STATUS: Record<string, [string, string]> = {
  COLLECTING: ['Orders coming in', 'run'], DUE: ['Payment due', 'run'], OVERDUE: ['Overdue', 'bad'],
  RECEIVED: ['Received', 'ok'], SHORT: ['Paid less', 'bad'], EXCESS: ['Paid more', 'run'],
}
const day = (iso: string) => date(new Date(iso + 'T00:00').getTime())

export function PayoutsPage() {
  const o = useOutlet()
  const [tab, setTab] = useState<Tab>('cycles')
  const [platform, setPlatform] = useState('ZOMATO')
  const setup = useLoad(() => api.get<PayoutSetup>(`${o.base}/payouts/setup`), [o.base])
  const canRecord = ['OWNER', 'MANAGER', 'ACCOUNTANT'].includes(o.role)
  const canSetUp = o.canEdit
  return (
    <div class="stack">
      <PageHead title="Zomato & Swiggy payouts" sub="What each payout cycle should bring, what actually arrived in the bank, and the platform's deductions.">
        <div class="pill-row">{PLATFORMS.map(([k, l]) => <button key={k} class={'pill' + (platform === k ? ' on' : '')} onClick={() => setPlatform(k)}>{l}</button>)}</div>
      </PageHead>
      <Tabs tabs={[['cycles', 'Cycles'], ['payouts', 'Recorded payouts'], ['setup', 'Rate card & cycle'], ['check', 'Payout file check']]} on={tab} set={setTab} />
      <Loaded load={setup}>{(s) => (
        tab === 'cycles' ? <Cycles key={platform} platform={platform} s={s} canRecord={canRecord} goSetup={() => setTab('setup')} />
          : tab === 'payouts' ? <Payouts key={platform} platform={platform} canRecord={canRecord} />
          : tab === 'setup' ? <Setup key={platform} platform={platform} s={s} canEdit={canSetUp} reload={setup.reload} />
          : <FileCheck platform={platform} />
      )}</Loaded>
    </div>
  )
}

// ---------------------------------------------------------------- cycles

function Cycles({ platform, s, canRecord, goSetup }: { platform: string; s: PayoutSetup; canRecord: boolean; goSetup: () => void }) {
  const o = useOutlet()
  const [weeks, setWeeks] = useState('8')
  const load = useLoad(() => api.get<SettleCycle[]>(`${o.base}/payouts/cycles${qs({ platform, weeks })}`), [o.base, platform, weeks])
  const [orders, setOrders] = useState<SettleCycle | null>(null)
  const [record, setRecord] = useState<SettleCycle | null>(null)
  const hasCard = s.rateCards.some((c) => c.platform === platform)
  const cfg = s.cycles.find((c) => c.platform === platform)
  return (
    <div class="stack">
      {(!hasCard || !cfg?.saved) && <div class="warn">
        {!hasCard ? `Add ${pName(platform)}'s rate card (commission, fees, TDS) to see what each cycle should pay. ` : ''}
        {!cfg?.saved ? `Set when ${pName(platform)} pays you (the payout cycle); weekly from Monday is assumed for now. ` : ''}
        <button class="link" onClick={goSetup}>Set up now</button>
      </div>}
      <div class="row"><Select value={weeks} onValue={setWeeks} label="Period" options={[['4', 'Last 4 weeks'], ['8', 'Last 8 weeks'], ['13', 'Last 3 months'], ['26', 'Last 6 months']]} /></div>
      <Loaded load={load}>{(cycles) => cycles.length === 0 ? <Empty>No cycles yet.</Empty> : (
        <div class="card flush"><div class="scroll"><table class="table">
          <thead><tr><th>Orders of</th><th>Pay date</th><th class="num">Orders</th><th class="num">Order value</th><th class="num">Should receive</th><th class="num">Received</th><th>Status</th><th /></tr></thead>
          <tbody>{cycles.map((c) => {
            const [label, cls] = STATUS[c.status] ?? [c.status, 'grey']
            const diff = c.receipts.length ? c.cleared - c.gross : null
            return (
              <tr key={c.start}>
                <td>{day(c.start)}{c.start !== c.end && <> – {day(c.end)}</>}</td>
                <td>{day(c.due)}</td>
                <td class="num">{c.delivered}{c.cancelled > 0 && <div class="small muted">{c.cancelled} cancelled</div>}</td>
                <td class="num">{money(c.gross)}</td>
                <td class="num">{c.ratesMissing ? <span class="muted" title="No rate card for some orders">—</span> : money(c.expected.net)}</td>
                <td class="num">{c.receipts.length ? money(c.received) : '—'}
                  {diff !== null && Math.abs(diff) > c.tolerance && <div class="small bad-text">{diff < 0 ? 'Short ' : 'Extra '}{money(Math.abs(diff))}</div>}</td>
                <td><span class={'badge ' + cls}>{label}</span></td>
                <td class="right nowrap">
                  <button class="btn ghost small" onClick={() => setOrders(c)}>Orders</button>
                  {canRecord && c.status !== 'COLLECTING' && c.status !== 'RECEIVED' && <button class="btn small" onClick={() => setRecord(c)}>Record payout</button>}
                </td>
              </tr>
            )
          })}</tbody>
        </table></div></div>
      )}</Loaded>
      <p class="small muted">"Should receive" = order value minus the commission, fees, GST on fees, TDS/TCS and the GST the platform pays for you, worked out from your rate card. A cycle is Received when what arrived plus the deductions you entered matches the order value.</p>
      {orders && <CycleOrders platform={platform} c={orders} onClose={() => setOrders(null)} />}
      {record && <RecordPayout platform={platform} c={record} today={s.today} onClose={() => setRecord(null)} onSaved={() => { setRecord(null); load.reload() }} />}
    </div>
  )
}

function CycleOrders({ platform, c, onClose }: { platform: string; c: SettleCycle; onClose: () => void }) {
  const o = useOutlet()
  const load = useLoad(() => api.get<CycleOrder[]>(`${o.base}/payouts/cycle-orders${qs({ platform, start: c.start })}`), [o.base, platform, c.start])
  return (
    <Modal title={`${pName(platform)} orders ${day(c.start)} – ${day(c.end)}`} wide onClose={onClose}>
      <Loaded load={load}>{(rows) => rows.length === 0 ? <Empty>No orders in this cycle.</Empty> : (
        <div class="scroll"><table class="table small">
          <thead><tr><th>Bill</th><th>Order ID</th><th>When</th><th class="num">Bill total</th><th class="num">Deductions</th><th class="num">Should receive</th></tr></thead>
          <tbody>{rows.map((r) => (
            <tr key={r.billId} class={r.status === 'VOID' ? 'muted' : ''}>
              <td>{r.label}{r.status === 'VOID' && <span class="badge grey"> Cancelled</span>}</td>
              <td class="mono">{r.platformRef || <span class="bad-text">missing</span>}</td>
              <td>{dateTime(r.at)}</td>
              <td class="num">{money(r.total)}</td>
              <td class="num">{r.expected ? money(r.total - r.expected.net) : '—'}</td>
              <td class="num">{r.expected ? money(r.expected.net) : '—'}</td>
            </tr>
          ))}</tbody>
        </table></div>
      )}</Loaded>
    </Modal>
  )
}

function RecordPayout({ platform, c, today, onClose, onSaved }: { platform: string; c: SettleCycle; today: string; onClose: () => void; onSaved: () => void }) {
  const o = useOutlet()
  const e = c.expected
  const [rid] = useState(requestId)
  const [on, setOn] = useState(today)
  const [received, setReceived] = useState<number | null>(c.ratesMissing ? null : e.net)
  const [commission, setCommission] = useState<number | null>(e.commission)
  const [fees, setFees] = useState<number | null>(e.paymentFee + e.fixedFee)
  const [gstOnFees, setGstOnFees] = useState<number | null>(e.gstOnFees)
  const [tds, setTds] = useState<number | null>(e.tds)
  const [tcs, setTcs] = useState<number | null>(e.tcs)
  const [gst95, setGst95] = useState<number | null>(e.gstByPlatform)
  const [other, setOther] = useState<number | null>(0)
  const [utr, setUtr] = useState('')
  const [note, setNote] = useState('')
  const a = useAction()
  const parts = [commission, fees, gstOnFees, tds, tcs, gst95, other]
  const cleared = (received ?? 0) + parts.reduce<number>((s, x) => s + (x ?? 0), 0)
  const diff = cleared - c.gross
  const save = () => a.run(async () => {
    if (received === null || received <= 0) throw new Invalid('Enter the amount received in the bank.', 'बैंक में मिली राशि लिखें।')
    if (parts.some((x) => x === null)) throw new Invalid('Check the deduction amounts.', 'कटौती की राशियाँ जाँचें।')
    await api.post(`${o.base}/payouts`, {
      platform, windowStart: c.start, windowEnd: c.end, receivedOn: on, received, commission, fees, gstOnFees, tds, tcs, gstByPlatform: gst95, other,
      utr: utr.trim(), note: note.trim(), expected: c.ratesMissing ? 0 : e.net, requestId: rid,
    })
    onSaved()
  }, 'Payout recorded')
  const amt = (label: string, v: number | null, set: (p: number | null) => void, hint?: string) => <Field label={label} hint={hint}><MoneyInput paise={v} onPaise={set} /></Field>
  return (
    <Modal title={`${pName(platform)} payout for ${day(c.start)} – ${day(c.end)}`} wide onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy} onClick={() => void save()}>Record payout</button>
    </>}>
      <div class="stack">
        <p class="small muted">Copy the figures from {pName(platform)}'s payout statement. They start filled with what your rate card expects.</p>
        <div class="grid2">
          <Field label="Received on"><input class="input" type="date" value={on} max={today} onInput={(ev) => setOn(ev.currentTarget.value)} /></Field>
          {amt('Amount received in bank', received, setReceived)}
          {amt('Commission', commission, setCommission)}
          {amt('Payment gateway & other fees', fees, setFees)}
          {amt('GST on fees', gstOnFees, setGstOnFees)}
          {amt('TDS', tds, setTds)}
          {amt('TCS', tcs, setTcs)}
          {amt('GST paid by platform (9(5))', gst95, setGst95, 'The food GST the platform pays to the government for you.')}
          {amt('Other deductions', other, setOther, 'Ads, penalties, cancellations charged to you.')}
          <Field label="UTR / bank reference"><Input value={utr} onValue={(v) => setUtr(v.toUpperCase())} maxLength={40} /></Field>
        </div>
        <Field label="Note"><Input value={note} onValue={setNote} maxLength={200} /></Field>
        <div class={Math.abs(diff) <= c.tolerance ? 'okmsg' : 'warn'}>
          Received + deductions = {money(cleared)} against order value {money(c.gross)}
          {Math.abs(diff) > c.tolerance && <> · {diff < 0 ? 'short by ' : 'more by '}{money(Math.abs(diff))}. Check the statement or raise it with {pName(platform)}.</>}
        </div>
        <ErrorBox error={a.error} />
      </div>
    </Modal>
  )
}

// ---------------------------------------------------------------- recorded payouts

function Payouts({ platform, canRecord }: { platform: string; canRecord: boolean }) {
  const o = useOutlet()
  const load = useLoad(() => api.get<PayoutReceipt[]>(`${o.base}/payouts${qs({ platform })}`), [o.base, platform])
  const [cancel, setCancel] = useState<PayoutReceipt | null>(null)
  return (
    <>
      <Loaded load={load}>{(rows) => rows.length === 0 ? <Empty>No {pName(platform)} payouts recorded yet. Record one from the Cycles tab.</Empty> : (
        <div class="card flush"><div class="scroll"><table class="table">
          <thead><tr><th>Received</th><th>Cycle</th><th class="num">In bank</th><th class="num">Deductions</th><th>UTR</th><th>By</th><th /></tr></thead>
          <tbody>{rows.map((p) => (
            <tr key={p.id} class={p.voided ? 'muted' : ''}>
              <td>{day(p.receivedOn)}{p.voided && <div><span class="badge grey">Cancelled</span> <span class="small">{p.voidReason}</span></div>}</td>
              <td>{day(p.windowStart)} – {day(p.windowEnd)}</td>
              <td class="num">{money(p.received)}</td>
              <td class="num">{money(p.cleared - p.received)}</td>
              <td class="mono">{p.utr}{p.note && <div class="small muted">{p.note}</div>}</td>
              <td class="small">{p.by}<div class="muted">{dateTime(p.createdAt)}</div></td>
              <td class="right">{canRecord && !p.voided && <button class="btn ghost small" onClick={() => setCancel(p)}>Cancel</button>}</td>
            </tr>
          ))}</tbody>
        </table></div></div>
      )}</Loaded>
      {cancel && <CancelPayout p={cancel} onClose={() => setCancel(null)} onDone={() => { setCancel(null); load.reload() }} />}
    </>
  )
}

function CancelPayout({ p, onClose, onDone }: { p: PayoutReceipt; onClose: () => void; onDone: () => void }) {
  const o = useOutlet()
  const [reason, setReason] = useState('')
  const a = useAction()
  const go = () => a.run(async () => { await api.post(`${o.base}/payouts/${p.id}/void`, { reason: reason.trim() }); onDone() }, 'Payout cancelled')
  return (
    <Modal title="Cancel this payout?" onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Keep</button>
      <button class="btn danger" disabled={a.busy || reason.trim().length < 3} onClick={() => void go()}>Cancel payout</button>
    </>}>
      <p>{money(p.received)} received on {day(p.receivedOn)}. Its accounts entry is reversed; the record stays, marked cancelled.</p>
      <Field label="Reason"><Input value={reason} onValue={setReason} maxLength={200} autoFocus /></Field>
      <ErrorBox error={a.error} />
    </Modal>
  )
}

// ---------------------------------------------------------------- set-up: cycle and rate cards

function Setup({ platform, s, canEdit, reload }: { platform: string; s: PayoutSetup; canEdit: boolean; reload: () => void }) {
  const o = useOutlet()
  const cards = s.rateCards.filter((c) => c.platform === platform)
  const [edit, setEdit] = useState<RateCard | 'new' | null>(null)
  const del = async (c: RateCard) => {
    if (!await confirmDialog('Delete this rate card?', <p>Orders from {day(c.effectiveFrom)} will use the card before it, if there is one.</p>, 'Delete')) return
    if (await act(() => api.del(`${o.base}/payouts/rate-cards/${c.id}`), 'Deleted') !== undefined) reload()
  }
  return (
    <div class="stack">
      <CycleForm key={platform} c={s.cycles.find((c) => c.platform === platform)!} canEdit={canEdit} reload={reload} />
      <div class="card stack">
        <div class="row"><h3 class="grow">{pName(platform)} rate cards</h3>{canEdit && <button class="btn small" onClick={() => setEdit('new')}>Add rate card</button>}</div>
        <p class="small muted">The terms in your {pName(platform)} agreement. When they change, add a new card from the date they changed; older orders keep the old card.</p>
        {cards.length === 0 ? <Empty>No rate card yet.</Empty> : (
          <div class="scroll"><table class="table small">
            <thead><tr><th>From</th><th>Commission</th><th>Payment fee</th><th>Fixed fee</th><th>GST on fees</th><th>TDS / TCS</th><th>Food GST paid by platform</th><th /></tr></thead>
            <tbody>{cards.map((c) => (
              <tr key={c.id}>
                <td>{day(c.effectiveFrom)}</td>
                <td>{pct(c.commissionBps)} <span class="muted">{c.commissionBase === 'GROSS_WITH_TAX' ? 'of bill total' : 'of food after discount' + (c.commissionOnPackaging ? ' + packing' : '')}</span></td>
                <td>{pct(c.paymentFeeBps)}</td>
                <td>{money(c.fixedFeePerOrder)}</td>
                <td>{pct(c.gstOnFeesBps)}</td>
                <td>{pct(c.tdsBps)} / {pct(c.tcsBps)}</td>
                <td>{c.platformPaysGst ? 'Yes' : 'No'}</td>
                <td class="right nowrap">{canEdit && <><button class="btn ghost small" onClick={() => setEdit(c)}>Edit</button><button class="btn ghost small" onClick={() => void del(c)}>Delete</button></>}</td>
              </tr>
            ))}</tbody>
          </table></div>
        )}
      </div>
      {edit && <RateCardEdit platform={platform} c={edit === 'new' ? null : edit} today={s.today} onClose={() => setEdit(null)} onSaved={() => { setEdit(null); reload() }} />}
    </div>
  )
}

function CycleForm({ c, canEdit, reload }: { c: CycleCfg; canEdit: boolean; reload: () => void }) {
  const o = useOutlet()
  const [type, setType] = useState(c.type)
  const [startDay, setStartDay] = useState(String(c.windowStartDay))
  const [payDay, setPayDay] = useState(String(c.payoutDay))
  const [n, setN] = useState(String(c.everyNDays))
  const [anchor, setAnchor] = useState(c.anchor)
  const [skipSunday, setSkipSunday] = useState(c.skipSunday)
  const a = useAction()
  const save = () => a.run(async () => {
    const num = (t: string) => Number.parseInt(t, 10)
    await api.post(`${o.base}/payouts/cycle`, { platform: c.platform, type, windowStartDay: num(startDay), payoutDay: num(payDay), everyNDays: num(n), anchor, skipSunday })
    reload()
  }, 'Saved')
  const weekly = type === 'WEEKLY'
  return (
    <div class="card stack">
      <h3>When {pName(c.platform)} pays you</h3>
      <div class="grid2">
        <Field label="Payout cycle"><Select value={type} onValue={(v) => { setType(v); if (v === 'WEEKLY' && Number(payDay) > 7) setPayDay('4') }} disabled={!canEdit}
          options={[['WEEKLY', 'Weekly'], ['DAILY', 'Daily'], ['EVERY_N_DAYS', 'Every few days']]} /></Field>
        {weekly && <Field label="Order week starts on"><Select value={startDay} onValue={setStartDay} options={DAYS} disabled={!canEdit} /></Field>}
        {type === 'EVERY_N_DAYS' && <>
          <Field label="Days in a cycle"><Input value={n} onValue={setN} inputMode="numeric" maxLength={2} disabled={!canEdit} /></Field>
          <Field label="A cycle started on"><input class="input" type="date" value={anchor} disabled={!canEdit} onInput={(e) => setAnchor(e.currentTarget.value)} /></Field>
        </>}
        {weekly ? <Field label="Paid on (after the week ends)"><Select value={payDay} onValue={setPayDay} options={DAYS} disabled={!canEdit} /></Field>
          : <Field label="Paid how many days after the cycle ends"><Input value={payDay} onValue={setPayDay} inputMode="numeric" maxLength={2} disabled={!canEdit} /></Field>}
      </div>
      <Check checked={skipSunday} onChange={(v) => canEdit && setSkipSunday(v)}>A payout due on Sunday comes on Monday</Check>
      <ErrorBox error={a.error} />
      {canEdit && <div><button class="btn" disabled={a.busy} onClick={() => void save()}>Save cycle</button></div>}
    </div>
  )
}

function RateCardEdit({ platform, c, today, onClose, onSaved }: { platform: string; c: RateCard | null; today: string; onClose: () => void; onSaved: () => void }) {
  const o = useOutlet()
  const p = (bps: number) => String(bps / 100)
  const [from, setFrom] = useState(c?.effectiveFrom ?? today)
  const [commission, setCommission] = useState(p(c?.commissionBps ?? 0))
  const [base, setBase] = useState(c?.commissionBase ?? 'AFTER_DISCOUNT_BEFORE_TAX')
  const [onPack, setOnPack] = useState(c?.commissionOnPackaging ?? true)
  const [pg, setPg] = useState(p(c?.paymentFeeBps ?? 0))
  const [fixed, setFixed] = useState<number | null>(c?.fixedFeePerOrder ?? 0)
  const [gstFees, setGstFees] = useState(p(c?.gstOnFeesBps ?? 1800))
  const [tds, setTds] = useState(p(c?.tdsBps ?? 10))
  const [tcs, setTcs] = useState(p(c?.tcsBps ?? 0))
  const [gst95, setGst95] = useState(c?.platformPaysGst ?? true)
  const [tolOrder, setTolOrder] = useState<number | null>(c?.tolerancePerOrder ?? 100)
  const [tolPayout, setTolPayout] = useState<number | null>(c?.tolerancePerPayout ?? 1000)
  const a = useAction()
  const save = () => a.run(async () => {
    const bps = (t: string, what: string) => { const v = parsePct(t); if (v === null) throw new Invalid(`Check the ${what} percentage.`, `${what} का प्रतिशत जाँचें।`); return v }
    if (fixed === null || tolOrder === null || tolPayout === null) throw new Invalid('Check the amounts.', 'राशियाँ जाँचें।')
    await api.post(`${o.base}/payouts/rate-cards`, {
      id: c?.id ?? null, platform, effectiveFrom: from, commissionBps: bps(commission, 'commission'), commissionBase: base, commissionOnPackaging: onPack,
      paymentFeeBps: bps(pg, 'payment fee'), fixedFeePerOrder: fixed, gstOnFeesBps: bps(gstFees, 'GST on fees'), tdsBps: bps(tds, 'TDS'), tcsBps: bps(tcs, 'TCS'),
      platformPaysGst: gst95, tolerancePerOrder: tolOrder, tolerancePerPayout: tolPayout,
    })
    onSaved()
  }, 'Rate card saved')
  return (
    <Modal title={`${pName(platform)} rate card`} wide onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button>
    </>}>
      <div class="stack">
        <div class="grid2">
          <Field label="From date" hint="Orders on or after this date use this card."><input class="input" type="date" value={from} onInput={(e) => setFrom(e.currentTarget.value)} /></Field>
          <Field label="Commission %"><Input value={commission} onValue={setCommission} inputMode="decimal" maxLength={6} /></Field>
          <Field label="Commission is charged on"><Select value={base} onValue={setBase} options={[['AFTER_DISCOUNT_BEFORE_TAX', 'Food value after your discount, before GST'], ['GROSS_WITH_TAX', 'Whole bill including GST']]} /></Field>
          <Field label="Payment gateway fee %"><Input value={pg} onValue={setPg} inputMode="decimal" maxLength={6} /></Field>
          <Field label="Fixed fee per order (₹)"><MoneyInput paise={fixed} onPaise={setFixed} /></Field>
          <Field label="GST on fees %"><Input value={gstFees} onValue={setGstFees} inputMode="decimal" maxLength={6} /></Field>
          <Field label="TDS %" hint="Usually 0.1% (section 194-O)."><Input value={tds} onValue={setTds} inputMode="decimal" maxLength={6} /></Field>
          <Field label="TCS %"><Input value={tcs} onValue={setTcs} inputMode="decimal" maxLength={6} /></Field>
          <Field label="Allowed difference per order (₹)"><MoneyInput paise={tolOrder} onPaise={setTolOrder} /></Field>
          <Field label="Allowed difference per payout (₹)"><MoneyInput paise={tolPayout} onPaise={setTolPayout} /></Field>
        </div>
        {base === 'AFTER_DISCOUNT_BEFORE_TAX' && <Check checked={onPack} onChange={setOnPack}>Commission is also charged on packing charges</Check>}
        <Check checked={gst95} onChange={setGst95}>{pName(platform)} pays the food GST for you (section 9(5))</Check>
        <ErrorBox error={a.error} />
      </div>
    </Modal>
  )
}

// ---------------------------------------------------------------- payout file check (add-on)

const ISSUE: Record<string, string> = {
  MISSING_IN_PAYOUT: 'Billed, not in payout', MISSING_IN_POS: 'Paid, no bill here', SUGGESTED_MATCH: 'Possible match', STATUS_MISMATCH: 'Status differs',
  AMOUNT_MISMATCH: 'Amount differs', COMMISSION_WRONG: 'Commission wrong', PAYMENT_FEE_WRONG: 'Payment fee wrong', TAX_ON_FEES_WRONG: 'GST on fees wrong',
  TDS_WRONG: 'TDS wrong', TCS_WRONG: 'TCS wrong', CANCELLATION_DEDUCTION: 'Cancellation charged', OTHER_DEDUCTION: 'Other deduction',
  UNEXPLAINED_DEDUCTION: 'Unexplained deduction', PAYOUT_SHORT: 'Payout short', PAYOUT_EXCESS: 'Payout more', NO_RATE_CARD: 'No rate card',
}
const ISSUE_STATUS: [string, string][] = [['OPEN', 'Open'], ['RAISED', 'Raised with platform'], ['RESOLVED', 'Resolved']]

function FileCheck({ platform }: { platform: string }) {
  const o = useOutlet()
  const on = o.outlet.addons.includes('RECON') || o.role === 'SUPPORT'
  const load = useLoad(() => (on ? api.get<PayoutFile[]>(`${o.base}/payout-files`) : Promise.resolve([] as PayoutFile[])), [o.base, on])
  const [open, setOpen] = useState<number | null>(null)
  const [busy, setBusy] = useState(false)
  if (!on) return <div class="card"><p>The payout file check reads the payout statement Zomato or Swiggy sends you and checks every order against your bills and rate card: missing orders, wrong commission, extra deductions. It is an add-on; ask your Account Manager to switch it on.</p></div>
  const canUpload = ['OWNER', 'MANAGER', 'ACCOUNTANT'].includes(o.role)
  const pick = async (f: File | undefined) => {
    if (!f) return
    if (f.size > 20 * 1024 * 1024) { toast('The file is larger than 20 MB.', 'bad'); return }
    setBusy(true)
    const r = await act(() => api.upload<PayoutFile>(`${o.base}/payout-files${qs({ platform, name: f.name })}`, f))
    setBusy(false)
    if (r) { toast(r.duplicate ? 'This file was already uploaded' : 'File checked'); load.reload(); setOpen(r.id) }
  }
  return (
    <div class="stack">
      {canUpload && <div class="card stack">
        <h3>Check a {pName(platform)} payout file</h3>
        <p class="small muted">Download the payout or settlement report (Excel or CSV) from the {pName(platform)} partner app or email and upload it here. The file is kept unchanged for disputes.</p>
        <div><label class={'btn' + (busy ? ' disabled' : '')}>{busy ? 'Checking…' : 'Upload file'}
          <input type="file" accept=".csv,.xlsx,text/csv,application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" hidden disabled={busy}
            onChange={(e) => { const f = e.currentTarget.files?.[0]; e.currentTarget.value = ''; void pick(f) }} />
        </label></div>
      </div>}
      <Loaded load={load}>{(files) => {
        const mine = files.filter((f) => f.platform === platform)
        return mine.length === 0 ? <Empty>No {pName(platform)} files checked yet.</Empty> : (
          <div class="card flush"><table class="table">
            <thead><tr><th>File</th><th>Period</th><th class="num">Orders</th><th class="num">Net payout</th><th>Problems</th><th /></tr></thead>
            <tbody>{mine.map((f) => {
              const n = f.summary ? Object.values(f.summary.issues).reduce((s, x) => s + x, 0) : 0
              return (
                <tr key={f.id}>
                  <td>{f.fileName}<div class="small muted">{dateTime(f.uploadedAt)}</div></td>
                  <td>{f.from ? `${day(f.from)} – ${day(f.to ?? f.from)}` : '—'}</td>
                  <td class="num">{f.lineCount}</td>
                  <td class="num">{f.summary ? money(f.summary.net) : '—'}</td>
                  <td>{n === 0 ? <span class="badge ok">None</span> : <span class="badge bad">{n}</span>}</td>
                  <td class="right"><button class="btn ghost small" onClick={() => setOpen(f.id)}>Open</button></td>
                </tr>
              )
            })}</tbody>
          </table></div>
        )
      }}</Loaded>
      {open !== null && <FileDetail id={open} onClose={() => { setOpen(null); load.reload() }} />}
    </div>
  )
}

function FileDetail({ id, onClose }: { id: number; onClose: () => void }) {
  const o = useOutlet()
  const load = useLoad(() => api.get<PayoutFileDetail>(`${o.base}/payout-files/${id}`), [o.base, id])
  const [edit, setEdit] = useState<ReconIssue | null>(null)
  const canChange = ['OWNER', 'MANAGER', 'ACCOUNTANT'].includes(o.role)
  const rerun = () => act(() => api.post(`${o.base}/payout-files/${id}/rerun`), 'Checked again').then(load.reload)
  const remove = async () => {
    if (!await confirmDialog('Delete this payout file?', <p>The file and its problem list are removed. Recorded payouts are not touched.</p>, 'Delete')) return
    if (await act(() => api.del(`${o.base}/payout-files/${id}`), 'Deleted') !== undefined) onClose()
  }
  return (
    <Modal title="Payout file" wide onClose={onClose}>
      <Loaded load={load}>{({ file: f, issues }) => {
        const s = f.summary
        return (
          <div class="stack">
            <div class="row" style={{ flexWrap: 'wrap', gap: 6 }}>
              <b class="grow">{f.fileName}</b>
              <button class="btn ghost small" onClick={() => void act(() => download(`${o.base}/payout-files/${id}/export`, `payout-check-${f.platform.toLowerCase()}-${f.from ?? id}.csv`))}>Download problems (CSV)</button>
              {canChange && <button class="btn ghost small" onClick={() => void rerun()}>Check again</button>}
              {o.role === 'OWNER' && <button class="btn ghost small" onClick={() => void remove()}>Delete</button>}
            </div>
            {s && <div class="grid2 small">
              <div>Orders in file: <b>{s.lines}</b> ({s.delivered} delivered, {s.cancelled} cancelled) · matched with bills: <b>{s.matched}</b></div>
              <div>Order value {money(s.orderTotal)} · deductions {money(s.actualDeductions)} (expected {money(s.expectedDeductions)}) · net <b>{money(s.net)}</b></div>
              {s.received !== null && <div>Recorded as received: {money(s.received)}{s.difference !== null && s.difference !== 0 && <span class="bad-text"> · difference {money(s.difference)}</span>}</div>}
              {s.warnings.length > 0 && <div class="warn">{s.warnings.join(' ')}</div>}
            </div>}
            {issues.length === 0 ? <div class="okmsg">No problems found. Every order matches your bills and rate card.</div> : (
              <div class="scroll"><table class="table small">
                <thead><tr><th>Problem</th><th>Order ID</th><th>Bill</th><th class="num">Expected</th><th class="num">In file</th><th>Details</th><th>Status</th></tr></thead>
                <tbody>{issues.map((i) => (
                  <tr key={i.id}>
                    <td><b>{ISSUE[i.category] ?? i.category}</b></td>
                    <td class="mono">{i.orderRef}</td>
                    <td>{i.billLabel}</td>
                    <td class="num">{rupees(i.expected)}</td>
                    <td class="num">{rupees(i.actual)}</td>
                    <td style={{ maxWidth: 320 }}>{i.details}{i.note && <div class="muted">Note: {i.note}</div>}</td>
                    <td>{canChange ? <button class="link" onClick={() => setEdit(i)}>{ISSUE_STATUS.find(([k]) => k === i.status)?.[1] ?? i.status}</button>
                      : ISSUE_STATUS.find(([k]) => k === i.status)?.[1] ?? i.status}</td>
                  </tr>
                ))}</tbody>
              </table></div>
            )}
          </div>
        )
      }}</Loaded>
      {edit && <IssueEdit i={edit} onClose={() => setEdit(null)} onSaved={() => { setEdit(null); load.reload() }} />}
    </Modal>
  )
}

function IssueEdit({ i, onClose, onSaved }: { i: ReconIssue; onClose: () => void; onSaved: () => void }) {
  const o = useOutlet()
  const [status, setStatus] = useState(i.status)
  const [note, setNote] = useState(i.note)
  const a = useAction()
  const save = () => a.run(async () => { await api.post(`${o.base}/recon-issues/${i.id}`, { status, note: note.trim() }); onSaved() }, 'Saved')
  return (
    <Modal title={ISSUE[i.category] ?? i.category} onClose={onClose} foot={<>
      <button class="btn ghost" onClick={onClose}>Cancel</button>
      <button class="btn" disabled={a.busy} onClick={() => void save()}>Save</button>
    </>}>
      <div class="stack">
        <p class="small">{i.orderRef} {i.billLabel && `· ${i.billLabel}`} · {i.details}</p>
        <Field label="Status"><Select value={status} onValue={setStatus} options={ISSUE_STATUS} /></Field>
        <Field label="Note" hint="e.g. the platform's ticket number."><Input value={note} onValue={setNote} maxLength={500} /></Field>
        <ErrorBox error={a.error} />
      </div>
    </Modal>
  )
}
