// JSON shapes of the Tellex API (mirrors the Kotlin @Serializable classes). Money is in paise (integer); times are epoch ms.

export type Id = string

// ---- sign-in, businesses
export interface Account { id: Id; phone: string; name: string; admin: boolean }
export interface OtpRes { ok: boolean; resendAfter: number; testCode?: string | null }
export interface SessionRes { token: string; account: Account }
export interface OutletSummary {
  id: Id; name: string; status: string; plan: string; planExpires: string | null; addons: string[]
  usable: boolean; reason: string; setupDone: boolean; role: string
}
export interface Business { id: Id; name: string; role: string; status: string; city: string; outlets: OutletSummary[] }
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
export interface DayRes { current: WorkPeriod | null; summary: DaySummary | null }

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

// ---- Tellex super admin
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
