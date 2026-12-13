// JSON shapes of the DineX API (mirrors the Kotlin @Serializable classes). Money is in paise (integer); times are epoch ms.

export type Id = string

// ---- sign-in, businesses
export interface Account { id: Id; phone: string; name: string; admin: boolean }
export interface OtpRes { ok: boolean; resendAfter: number; testCode?: string | null }
export interface SessionRes { token: string; account: Account }
export interface OutletSummary {
  id: Id; name: string; status: string; plan: string; planExpires: string | null; addons: string[]
  usable: boolean; reason: string; setupDone: boolean; role: string
}
/** The restaurant's finished colour set, made by the server (never worked out here). Field names map to CSS variables in theme.ts. */
export interface ThemeTokens {
  primary: string; onPrimary: string; primaryText: string; primaryDark: string; onPrimaryDark: string; primarySoft: string; primaryMid: string; primaryBright: string
}
/** What the Colours screen shows: the pick, the set every screen will use, and anything worth telling the owner. */
export interface ThemeDto {
  /** The server leaves out what is empty, so a missing pick/updatedAt means none. */
  pick?: string | null; isDefault: boolean; tokens: ThemeTokens; adjust?: '' | 'DARKENED' | 'DARK_TEXT'; warnings: string[]; updatedAt?: number | null
}
export interface Business { id: Id; name: string; role: string; status: string; city: string; outlets: OutletSummary[]; theme?: ThemeTokens | null }
export interface MeRes { account: Account; outlets: unknown[] }

export interface OutletProfile {
  name: string; address: string; phone: string; email: string; gstin: string; fssai: string; stateName: string; timezone: string
  billFooter: string; billPrefix: string; billStartNo: number; taxMode: string; priceInclusive: boolean; interState: boolean
  defaultTaxBps: number; roundOff: boolean; upiId: string; upiName: string; printUpiQr: boolean; setupDone: boolean
}
export interface OutletSettings {
  parcelChargeType: string; parcelChargeValue: number; deliveryChargeType: string; deliveryChargeValue: number
  cashierMaxDiscountBps: number; idleLockMinutes: number; autoPrintKot: boolean; autoPrintBill: boolean; billCopies: number; kotCopies: number
  blockOutOfStock: boolean; ownerOnlyVoid: boolean; walletBonusBps: number; avgBillTarget: number; discountCapBps: number
  reportEmail: string; offlineLimitHours: number
}
export interface BizMember { phone: string; name: string; role: string; allOutlets: boolean; outlets: Id[] }

// ---- staff and devices
export interface Staff {
  id: Id; name: string; phone: string; role: string; active: boolean; allOutlets: boolean; outlets: Id[]
  hasPin: boolean; locked: boolean; linkedAccount: boolean
}
export interface DeviceRow {
  id: Id; kind: string; label: string; name: string; platform: string; appVersion: string
  registeredAt: number; lastSeen: number | null; active: boolean; pendingOffline: number
  /** Print helper: printers installed on its computer. */
  printers?: string[]
}
export interface DeviceCode { code: string; appLink: string; webLink: string; expiresAt: number; kind: string }
export interface DeviceRegisterRes {
  deviceId: Id; token: string; kind: string; label: string; outletId: Id; outletName: string; businessId: Id; businessName: string; server: string
}
export interface StaffBrief { id: Id; name: string; role: string }
export interface Entitlement { usable: boolean; reason: string; status: string; plan: string; planExpires: string | null; addons: string[] }
export interface DeviceHello {
  deviceId: Id; kind: string; label: string; name: string; outletId: Id; outletName: string; businessId: Id; businessName: string
  entitlement: Entitlement; serverTime: number; server: string; timezone: string; idleLockMinutes: number; offlineLimitHours: number
  staff: StaffBrief | null; perms: string[]
  /** The restaurant's colour set; missing = the DineX default. */
  theme?: ThemeTokens | null
}
export interface StaffLoginRes { token: string; staff: StaffBrief; perms: string[]; idleMinutes: number }
export interface ApproveRes { approval: string; approver: string }

// ---- menu (website)
export interface Prices { dineIn: number; takeaway?: number | null; delivery?: number | null; swiggy?: number | null; zomato?: number | null }
export type PriceOverride = { [K in keyof Prices]?: number | null }
export interface KitchenRow { id: Id; name: string; sortOrder: number; active: boolean; printerId: Id | null; printKot: boolean; showOnScreen: boolean }
export interface CategoryRow { id: Id; name: string; nameHi: string; kitchenId: Id | null; sortOrder: number; active: boolean }
export interface ItemRow {
  id: Id; code: string; name: string; nameHi: string; categoryId: Id; kitchenId: Id | null; isVeg: boolean; taxBps: number | null
  prices: Prices; trackStock: boolean; lowStockAlert: number; sortOrder: number; active: boolean; available: boolean; hidden: boolean
  priceOverride: PriceOverride; taxOverride: number | null; kitchenOverride: Id | null; stockQty: number; addonGroupIds: Id[]
}
export interface VariantRow {
  id: Id; itemId: Id; name: string; nameHi: string; prices: Prices; sortOrder: number; active: boolean; available: boolean; priceOverride: PriceOverride
}
export interface AddonGroupRow { id: Id; name: string; nameHi: string; minSelect: number; maxSelect: number; sortOrder: number; active: boolean }
export interface AddonOptionRow { id: Id; groupId: Id; name: string; nameHi: string; price: number; isVeg: boolean; sortOrder: number; active: boolean }
export interface MenuAdmin {
  kitchens: KitchenRow[]; categories: CategoryRow[]; items: ItemRow[]; variants: VariantRow[]; addonGroups: AddonGroupRow[]; addons: AddonOptionRow[]
}
export interface MenuImportRow { line: number; code: string; name: string; category: string; error: string | null }
export interface MenuImportRes { added: number; rows: MenuImportRow[] }
export interface PrinterRow {
  id: Id; name: string; connection: string; address: string; port: number; paperMm: number
  stationDeviceId: Id | null; stationName: string; isBillPrinter: boolean; active: boolean
}
export interface AreaRow { id: Id; name: string; sortOrder: number; active: boolean }
export interface TableRow { id: Id; areaId: Id; name: string; capacity: number; sortOrder: number; active: boolean }
export interface FloorSetup { areas: AreaRow[]; tables: TableRow[] }
export interface RiderRow { id: Id; name: string; phone: string; active: boolean }

// ---- selling (POS)
export interface SellCategory { id: Id; name: string; nameHi: string; sortOrder: number }
export interface SellItem {
  id: Id; code: string; name: string; nameHi: string; categoryId: Id; isVeg: boolean; prices: Prices; taxBps: number | null
  available: boolean; trackStock: boolean; stockQty: number; sortOrder: number; addonGroupIds: Id[]
}
export interface SellVariant { id: Id; itemId: Id; name: string; nameHi: string; prices: Prices; available: boolean }
export interface SellAddonGroup { id: Id; name: string; nameHi: string; minSelect: number; maxSelect: number }
export interface SellAddon { id: Id; groupId: Id; name: string; nameHi: string; price: number; isVeg: boolean }
export interface SellMenu {
  version: number; categories: SellCategory[]; items: SellItem[]; variants: SellVariant[]; addonGroups: SellAddonGroup[]; addons: SellAddon[]
}

export interface OrderBrief {
  id: Id; no: number; type: string; tableId: Id | null; status: string; version: number; amount: number; itemCount: number
  since: number; waiter: string; customerName: string; customerPhone: string; platformRef: string; billRequested: boolean
  billId: Id | null; billLabel: string | null; billTotal: number | null; readyKots: number; openKots: number
}
export interface FloorTable { id: Id; name: string; areaId: Id; capacity: number; order: OrderBrief | null }
export interface Floor { serverTime: number; dayOpen: boolean; areas: { id: Id; name: string }[]; tables: FloorTable[]; others: OrderBrief[] }
export interface AddonPick { id: string; name: string; price: number; nameHi: string }
export interface OrderItem {
  id: Id; itemId: Id | null; name: string; nameHi: string; variant: string; addons: AddonPick[]; qty: number; unitPrice: number
  isNc: boolean; note: string; status: string; cancelReason: string; kotId: Id | null; kotNo: number | null
}
export interface Kot {
  id: Id; no: number; kitchen: string; status: string; kitchenStatus: string; isNc: boolean; createdAt: number; by: string
  print: string | null; printLate: boolean
}
export interface OrderDto {
  order: OrderBrief; tableName: string | null; guests: number; note: string; address: string; riderId: Id | null; customerId: Id | null
  items: OrderItem[]; kots: Kot[]
}
export interface KitchenItem { qty: number; name: string; nameHi: string; variant: string; addons: string[]; note: string; cancelled: boolean }
export interface KitchenTicket {
  id: Id; no: number; kitchenId: Id | null; kitchen: string; orderNo: number; type: string; table: string | null; platformRef: string
  kitchenStatus: string; isNc: boolean; createdAt: number; startedAt: number | null; readyAt: number | null; items: KitchenItem[]
}
export interface KitchenQueue { serverTime: number; tickets: KitchenTicket[] }

export interface BillLine { name: string; nameHi: string; qty: number; rate: number; amount: number; taxBps: number; isNc: boolean; isVeg: boolean; detail: string }
export interface ChargeLine { label: string; amount: number; taxBps: number }
export interface TaxRow { taxBps: number; taxable: number; cgst: number; sgst: number; igst: number }
export interface Preview {
  orderIds: Id[]; lines: BillLine[]; charges: ChargeLine[]; itemsGross: number; chargesGross: number; discount: number; taxable: number
  cgst: number; sgst: number; igst: number; roundOff: number; total: number; ncValue: number; unsentCount: number
}
export interface BillBrief {
  id: Id; label: string; type: string; table: string; customer: string; total: number; status: string; offline: boolean; createdAt: number; paidModes: string
}
export interface Payment { mode: string; amount: number; reference: string; at: number }
export interface JobStatus {
  id: Id; kind: string; title: string; refId: Id | null; printer: string; status: string; error: string; late: boolean; createdAt: number
}
export interface BillDto {
  brief: BillBrief; customerPhone: string; customerGstin: string; itemsGross: number; discount: number; discountLabel: string
  charges: ChargeLine[]; taxable: number; cgst: number; sgst: number; igst: number; roundOff: number; ncValue: number
  lines: BillLine[]; taxRows: TaxRow[]; payments: Payment[]; voidReason: string; orderIds: Id[]; print: JobStatus[]
}
export interface Discount { kind: 'PERCENT' | 'FLAT'; value: number }
export interface PayIn { mode: string; amount: number; reference?: string; customerId?: Id | null }

// ---- day
export interface WorkPeriod {
  id: Id; openedAt: number; openedBy: string; openingCash: number; closedAt: number | null; closedBy: string | null
  expectedCash: number | null; countedCash: number | null; note: string
}
export interface DaySummary {
  wp: WorkPeriod; billCount: number; grossSales: number; discount: number; tax: number; netTotal: number
  byMode: { first: string; second: number }[]; voidCount: number; voidAmount: number; unpaidCount: number
  cancelledItems: number; cancelledValue: number; ncValue: number; cashIn: number; expectedCash: number; runningOrders: number
}
export interface DayRes { current: WorkPeriod | null; summary: DaySummary | null; last?: DaySummary | null }

// ---- customers, money
export interface Customer {
  id: Id; name: string; phone: string; address: string; gstin: string; active: boolean; isCredit: boolean; creditLimit: number
  outstanding: number; wallet: number; consent: boolean; optOut: boolean
}
export interface CustomerIn {
  id?: Id | null; name: string; phone: string; address: string; gstin: string; isCredit: boolean; creditLimit: number
  consent: boolean; optOut: boolean; active: boolean
}
export interface LedgerRow { at: number; narration: string; debit: number; credit: number; balance: number }
export interface ReceiptRes { id: Id; no: number; amount: number; dueAfter: number }
export interface TopUpRes { txnId: Id; paid: number; bonus: number; balance: number }
export interface ExpenseHead { id: Id; name: string; active: boolean }
export interface Voucher {
  id: Id; no: number; headId: Id; head: string; spentAt: number; amount: number; mode: string; paidTo: string; note: string
  deleted: boolean; by: string; createdAt: number
}
export interface StockRow { itemId: Id; code: string; name: string; category: string; qty: number; lowAlert: number; available: boolean }
export interface StockTxn { at: number; type: string; qty: number; reason: string; by: string }

// ---- DineX super admin
export interface AdminOutlet {
  id: Id; name: string; status: string; plan: string; planExpires: string | null; addons: string; note: string
  devices: number; lastSeen: number | null; maxDevices: number; aiCap: number; aiUsed: number
}
export interface AdminBusiness {
  id: Id; name: string; city: string; status: string; source: string; ownerPhone: string; ownerName: string; createdAt: number; note: string
  outlets: AdminOutlet[]
}
export interface PlatformAdmin { phone: string; name: string; fromServer: boolean }
export interface PlatformSettings { signupEnabled: boolean; trialDays: number }

// ---- sales dashboard (same shape on the website, the counter and the AI assistant)
export interface DashSlice { key: string; label: string; amount: number; count: number }
export interface DashHour { hour: number; sales: number; bills: number; peak: boolean }
export interface DashItem { name: string; qty: number; amount: number }
export interface DashCancel { at: number; item: string; qty: number; value: number; reason: string; by: string; table: string }
export interface DashPeriod { id: string; label: string; from: number; to: number | null }
export interface Dashboard {
  outlet: string; periodId: string; periodLabel: string; from: number; to: number; updatedAt: number
  dayOpen: boolean; openedAt: number | null; openedBy: string
  net: number; gross: number; bills: number; compareNet?: number | null; compareLabel: string; avg: number; avgTarget: number
  runningOrders: number; runningValue: number; tablesBusy: number; tablesTotal: number
  discount: number; discountPctBps: number; discountCapBps: number; cancelledItems: number; cancelledValue: number; voids: number; voidValue: number
  tax: number; netAfterTax: number; gstSlabLabel: string; byMode: DashSlice[]
  cashKnown: boolean; openingCash: number; cashSales: number; cashOut: number; otherCash: number; expectedCash: number
  hourly: DashHour[]; topItems: DashItem[]; cancelLog: DashCancel[]; channelMix: DashSlice[]; periods: DashPeriod[]
}

// ---- reports
export interface ReportInfo { type: string; group: string; groupLabel: string; label: string; labelHi: string; cashier: boolean }
export interface ReportCol { title: string; type: 'TEXT' | 'MONEY' | 'NUMBER'; weight: number }
export interface ReportTable {
  type: string; title: string; cols: ReportCol[]; rows: string[][]; totals: string[] | null; note: string; truncated: boolean
  outlets: string; from: number; to: number
}

// ---------------------------------------------------------------- Zomato / Swiggy

export interface AggOption { ref: string; name: string; price: number }
export interface AggItem { ref: string; name: string; qty: number; unitPrice: number; options: AggOption[]; note: string }
export interface AggOrder {
  id: number; platform: string; externalId: string; state: string
  customerName: string; customerPhone: string; address: string; note: string; items: AggItem[]
  subtotal: number; discount: number; platformDiscount: number; packaging: number; delivery: number; taxes: number; total: number; paymentMode: string
  receivedAt: number; acceptBy: number | null; prepMinutes: number; actedBy: string
  riderName: string; riderPhone: string; riderStatus: string; cancelReason: string; updatedAt: number
  issue: string; orderId: string; orderNo: number; billId: string; billLabel: string
}
export interface OnlineBoard {
  connected: boolean; enabled: boolean; autoAccept: boolean; prepMinutes: number; storeOpen: Record<string, boolean>
  status: string; statusMsg: string; orders: AggOrder[]; provider?: string
}
export interface ChannelRes {
  provider: string; apiBase: string; username: string; hasSecret: boolean; storeRef: string; autoAccept: boolean
  autoAcceptSecs: number; escalateSecs: number; prepMinutes: number; enabled: boolean; status: string; statusMsg: string
  webhookUrl: string; webhookToken: string | null; storeOpen: Record<string, boolean>; menuPushedAt: number | null; checkedAt: number | null
}
export interface AggEvent { at: number; kind: string; actor: string; details: string }
export interface AggCall { id: number; orderId: number | null; action: string; status: string; attempts: number; lastError: string; createdAt: number; doneAt: number | null; actor: string }
export interface OnlineDetail { order: AggOrder; events: AggEvent[]; calls: AggCall[]; raw: string }
export interface CheckRes { ok: boolean; message: string }
export interface HeaderKV { name: string; value: string }
export interface HttpProfile {
  method: 'GET' | 'POST'; url: string; headers: HeaderKV[]; bodyType: 'NONE' | 'FORM' | 'JSON' | 'TEXT'; body: string
  phoneFormat: 'TEN_DIGIT' | 'WITH_91' | 'PLUS_91'; successContains: string; failureContains: string; messageIdField: string; balanceUrl: string; balanceField: string
}
export interface MsgConnection {
  channel: string; enabled: boolean; profile: HttpProfile; hasKey: boolean; userName: string; senderId: string; entityId: string; requireOptIn: boolean
  status: string; statusMsg: string; checkedAt: number | null; lastOkAt: number | null; balanceText: string
}
export interface MsgEventCfg {
  event: string; label: string; labelHi: string; vars: string[]; toOwner: boolean; ttlMinutes: number; defaultText: string
  enabled: boolean; channels: string[]; delayMinutes: number; toPhone: string
}
export interface MsgTemplate { event: string; channel: string; templateId: string; text: string; params: string; language: string }
export interface MsgSetup {
  connections: MsgConnection[]; events: MsgEventCfg[]; templates: MsgTemplate[]; placeholders: string[]
  inboundReady: boolean; deliveryUrl: string; stopUrl: string; last7Days: { status: string; n: number }[]
}
export interface MsgLogRow {
  id: number; event: string; to: string; channel: string; status: string; attempts: number; lastError: string
  createdAt: number; sentAt: number | null; delivery: string; deliveredAt: number | null; text: string
}

// ---- Zomato / Swiggy payouts
export interface CycleCfg { platform: string; type: string; windowStartDay: number; payoutDay: number; everyNDays: number; anchor: string; skipSunday: boolean; saved: boolean }
export interface RateCard {
  id: Id | null; platform: string; effectiveFrom: string; commissionBps: number; commissionBase: string; commissionOnPackaging: boolean
  paymentFeeBps: number; fixedFeePerOrder: number; gstOnFeesBps: number; tdsBps: number; tcsBps: number; platformPaysGst: boolean
  tolerancePerOrder: number; tolerancePerPayout: number
}
export interface PayoutSetup { cycles: CycleCfg[]; rateCards: RateCard[]; today: string }
export interface ExpectedAmts { commission: number; paymentFee: number; fixedFee: number; gstOnFees: number; tds: number; tcs: number; gstByPlatform: number; net: number }
export interface PayoutReceipt {
  id: Id; platform: string; windowStart: string; windowEnd: string; receivedOn: string; received: number; commission: number; fees: number
  gstOnFees: number; tds: number; tcs: number; gstByPlatform: number; other: number; cleared: number; utr: string; note: string
  expectedAtRecord: number; voided: boolean; voidReason: string; by: string; createdAt: number
}
export interface SettleCycle {
  platform: string; start: string; end: string; due: string; status: string; delivered: number; cancelled: number; gross: number
  expected: ExpectedAmts; ratesMissing: boolean; received: number; cleared: number; tolerance: number; receipts: PayoutReceipt[]
}
export interface CycleOrder { billId: Id; label: string; at: number; status: string; platformRef: string; total: number; expected: ExpectedAmts | null }
export interface ReconSummary {
  platform: string; sheet: string; from: string | null; to: string | null; lines: number; delivered: number; cancelled: number; matched: number
  partialIds: number; orderTotal: number; commission: number; paymentFee: number; gstOnFees: number; tds: number; tcs: number; gstByPlatform: number
  other: number; net: number; expectedDeductions: number; actualDeductions: number; received: number | null; difference: number | null
  issues: Record<string, number>; columns: Record<string, string[]>; warnings: string[]
}
export interface PayoutFile { id: number; platform: string; fileName: string; uploadedAt: number; from: string | null; to: string | null; lineCount: number; summary: ReconSummary | null; duplicate: boolean }
export interface ReconIssue { id: number; category: string; orderRef: string; billLabel: string; expected: number; actual: number; details: string; status: string; note: string; updatedAt: number }
export interface PayoutFileDetail { file: PayoutFile; issues: ReconIssue[] }
