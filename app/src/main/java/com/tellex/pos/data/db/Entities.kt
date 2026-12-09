package com.tellex.pos.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.tellex.pos.core.TaxMode

typealias Role = com.tellex.pos.core.Role
enum class OrderType { DINE_IN, TAKEAWAY, DELIVERY, SWIGGY, ZOMATO, EXPRESS }
enum class OrderStatus { OPEN, BILLED, SETTLED, CANCELLED, MERGED }
enum class ItemStatus { ACTIVE, CANCELLED }
enum class KotStatus { ACTIVE, CANCELLED, DELETED }
enum class BillStatus { UNPAID, PAID, VOID }
enum class PayMode { CASH, CARD, UPI, CREDIT, WALLET, ONLINE }
enum class ChargeType { NONE, FIXED, PERCENT }
enum class PrinterType { BLUETOOTH, NETWORK }
enum class PrintStatus { PENDING, DONE, FAILED }
enum class StockTxnType { IN, OUT, SALE, SALE_REVERSAL, ADJUST }
enum class WalletTxnType { TOPUP, BONUS, SPEND, REFUND }
/** Kitchen display progress of a KOT (separate from [KotStatus], which is about cancellation). */
enum class KitchenStatus { NEW, PREPARING, READY, SERVED }
enum class DeviceKind { BROWSER, WAITER_APP }

@Entity(tableName = "restaurant_profile")
data class RestaurantProfile(
    @PrimaryKey val id: Int = 1,
    val name: String,
    val address: String = "",
    val phone: String = "",
    val email: String = "",
    val gstin: String = "",
    val fssai: String = "",
    val stateName: String = "",
    val logoPath: String? = null,
    val currencySymbol: String = "₹",
    val billFooter: String = "Thank you! Visit again.",
    val billPrefix: String = "",
    val billStartNo: Long = 1,
    val taxMode: TaxMode = TaxMode.GST_REGULAR,
    val priceInclusive: Boolean = false,
    val interState: Boolean = false,
    val defaultTaxBps: Int = 500,
    val roundOff: Boolean = true,
    val upiId: String = "",
    val upiName: String = "",
    val printUpiQrOnBill: Boolean = true,
    val setupComplete: Boolean = false,
    val recoveryHash: String = "",
    val recoverySalt: String = "",
    val updatedAt: Long = 0,
)

@Entity(tableName = "pos_settings")
data class PosSettings(
    @PrimaryKey val id: Int = 1,
    val parcelChargeType: ChargeType = ChargeType.NONE,
    val parcelChargeValue: Long = 0,   // paise if FIXED, bps if PERCENT
    val deliveryChargeType: ChargeType = ChargeType.NONE,
    val deliveryChargeValue: Long = 0,
    val cashierMaxDiscountBps: Int = 1000,
    val idleLockMinutes: Int = 10,
    val autoPrintKot: Boolean = true,
    val autoPrintBill: Boolean = true,
    val billCopies: Int = 1,
    val kotCopies: Int = 1,
    val blockOutOfStock: Boolean = false,
    val requireOwnerForAdminVoid: Boolean = true,
    val walletBonusBps: Int = 0,
    val smtpHost: String = "",
    val smtpPort: Int = 587,
    val smtpUser: String = "",
    val smtpPassEnc: String = "",
    val reportEmail: String = "",
    val smsApiUrl: String = "",
    val smsApiKeyEnc: String = "",
    val smsSenderId: String = "",
    val smsDltTemplateId: String = "",
    val smsOnBill: Boolean = false,
    /** Dashboard: average-bill target in paise (0 = not set). v2.3 */
    @ColumnInfo(defaultValue = "0") val avgBillTarget: Long = 0,
    /** Dashboard: discounts above this share of sales (bps) are flagged. v2.3 */
    @ColumnInfo(defaultValue = "500") val discountCapBps: Int = 500,
)

@Entity(tableName = "users", indices = [Index("active"), Index("uuid")])
data class User(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val phone: String = "",
    val role: Role,
    val pinHash: String,
    val pinSalt: String,
    val failedAttempts: Int = 0,
    val lockedUntil: Long = 0,
    val active: Boolean = true,
    val createdAt: Long,
    /** Stable id shared with the cloud (local ids differ between devices). */
    @ColumnInfo(defaultValue = "") val uuid: String = java.util.UUID.randomUUID().toString(),
)

@Entity(tableName = "delivery_persons", indices = [Index("uuid")])
data class DeliveryPerson(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val phone: String = "",
    val active: Boolean = true,
    /** Stable id shared with the cloud (local ids differ between devices). */
    @ColumnInfo(defaultValue = "") val uuid: String = java.util.UUID.randomUUID().toString(),
)

@Entity(tableName = "printers", indices = [Index("uuid")])
data class Printer(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val type: PrinterType,
    val address: String,         // BT MAC or IP
    val port: Int = 9100,
    val paperWidthMm: Int = 80,
    val isBillPrinter: Boolean = false,
    val active: Boolean = true,
    /** Stable id shared with the cloud (local ids differ between devices). */
    @ColumnInfo(defaultValue = "") val uuid: String = java.util.UUID.randomUUID().toString(),
)

@Entity(tableName = "kitchens", indices = [Index("uuid")])
data class Kitchen(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val printerId: Long? = null,
    val sortOrder: Int = 0,
    val active: Boolean = true,
    /** Print KOTs for this section (turn off when the kitchen uses only the screen). */
    @ColumnInfo(defaultValue = "1") val printKot: Boolean = true,
    /** Show this section's KOTs on the kitchen screen. */
    @ColumnInfo(defaultValue = "1") val showOnScreen: Boolean = true,
    /** Stable id shared with the cloud (local ids differ between devices). */
    @ColumnInfo(defaultValue = "") val uuid: String = java.util.UUID.randomUUID().toString(),
)

@Entity(tableName = "categories", indices = [Index("sortOrder"), Index("uuid")])
data class Category(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val nameHi: String = "",
    val kitchenId: Long? = null,
    val sortOrder: Int = 0,
    val active: Boolean = true,
    /** Stable id shared with the cloud (local ids differ between devices). */
    @ColumnInfo(defaultValue = "") val uuid: String = java.util.UUID.randomUUID().toString(),
)

@Entity(
    tableName = "menu_items",
    indices = [Index(value = ["code"], unique = true), Index("categoryId"), Index("active"), Index("uuid")],
)
data class MenuItem(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val code: String,
    val name: String,
    val nameHi: String = "",
    val categoryId: Long,
    val kitchenId: Long? = null,
    val isVeg: Boolean = true,
    val taxBps: Int? = null,
    val priceDineIn: Long,
    val priceTakeaway: Long? = null,
    val priceDelivery: Long? = null,
    val priceSwiggy: Long? = null,
    val priceZomato: Long? = null,
    val imagePath: String? = null,
    val trackStock: Boolean = false,
    val stockQty: Long = 0,
    val lowStockAlert: Long = 0,
    val sortOrder: Int = 0,
    val active: Boolean = true,
    val updatedAt: Long = 0,
    /** Stable id shared with the cloud (local ids differ between devices). */
    @ColumnInfo(defaultValue = "") val uuid: String = java.util.UUID.randomUUID().toString(),
) {
    fun priceFor(type: OrderType): Long = when (type) {
        OrderType.DINE_IN, OrderType.EXPRESS -> priceDineIn
        OrderType.TAKEAWAY -> priceTakeaway ?: priceDineIn
        OrderType.DELIVERY -> priceDelivery ?: priceTakeaway ?: priceDineIn
        OrderType.SWIGGY -> priceSwiggy ?: priceDelivery ?: priceDineIn
        OrderType.ZOMATO -> priceZomato ?: priceDelivery ?: priceDineIn
    }
}

@Entity(tableName = "table_areas", indices = [Index("uuid")])
data class TableArea(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val sortOrder: Int = 0,
    val active: Boolean = true,
    /** Stable id shared with the cloud (local ids differ between devices). */
    @ColumnInfo(defaultValue = "") val uuid: String = java.util.UUID.randomUUID().toString(),
)

@Entity(tableName = "dining_tables", indices = [Index("areaId"), Index("uuid")])
data class DiningTable(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val areaId: Long,
    val name: String,
    val capacity: Int = 4,
    val sortOrder: Int = 0,
    val active: Boolean = true,
    /** Stable id shared with the cloud (local ids differ between devices). */
    @ColumnInfo(defaultValue = "") val uuid: String = java.util.UUID.randomUUID().toString(),
)

@Entity(tableName = "work_periods", indices = [Index("closedAt")])
data class WorkPeriod(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val openedAt: Long,
    val openedBy: Long,
    val openingCash: Long,
    val closedAt: Long? = null,
    val closedBy: Long? = null,
    val expectedCash: Long? = null,
    val countedCash: Long? = null,
    val note: String = "",
)

@Entity(
    tableName = "orders",
    indices = [Index(value = ["uuid"], unique = true), Index("status"), Index("tableId"), Index("workPeriodId"), Index("createdAt")],
)
data class PosOrder(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String,
    val orderNo: Long,
    val type: OrderType,
    val tableId: Long? = null,
    val status: OrderStatus = OrderStatus.OPEN,
    val waiterId: Long? = null,
    val createdBy: Long,
    val customerId: Long? = null,
    val customerName: String = "",
    val customerPhone: String = "",
    val deliveryAddress: String = "",
    val deliveryPersonId: Long? = null,
    val platformRef: String = "",
    val guests: Int = 0,
    val note: String = "",
    val workPeriodId: Long,
    val billId: Long? = null,
    val createdAt: Long,
    val updatedAt: Long,
    /** A waiter asked the counter to prepare the bill. */
    val billRequestedAt: Long? = null,
    /** Zomato / Swiggy order received through the cloud (online_orders.id). */
    val onlineOrderId: Long? = null,
)

@Entity(
    tableName = "order_items",
    indices = [Index(value = ["uuid"], unique = true), Index("orderId"), Index("kotId"), Index("menuItemId")],
)
data class OrderItem(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String,
    val orderId: Long,
    val menuItemId: Long,
    val name: String,
    val nameHi: String = "",
    val isVeg: Boolean = true,
    val unitPrice: Long,
    val taxBps: Int,
    val qty: Int,
    val note: String = "",
    val kitchenId: Long? = null,
    val kotId: Long? = null,
    val isNc: Boolean = false,
    val status: ItemStatus = ItemStatus.ACTIVE,
    val cancelReason: String = "",
    val cancelledBy: Long? = null,
    val cancelledAt: Long? = null,
    val createdAt: Long,
    /** Chosen size/variant (null = item has none). [unitPrice] already includes the variant and add-ons. */
    val variantId: Long? = null,
    @ColumnInfo(defaultValue = "") val variantName: String = "",
    /** Chosen add-ons as JSON [AddonPick] list, prices per unit, frozen at order time. */
    @ColumnInfo(defaultValue = "[]") val addonsJson: String = "[]",
) {
    val lineTotal: Long get() = unitPrice * qty
}

@Entity(
    tableName = "kots",
    indices = [Index(value = ["uuid"], unique = true), Index("orderId"), Index("createdAt"), Index("workPeriodId")],
)
data class Kot(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String,
    val orderId: Long,
    val kotNo: Long,
    val kitchenId: Long? = null,
    val workPeriodId: Long,
    val status: KotStatus = KotStatus.ACTIVE,
    val isNc: Boolean = false,
    val ncReason: String = "",
    val reason: String = "",
    val actorId: Long? = null,
    val createdBy: Long,
    val createdAt: Long,
    @ColumnInfo(defaultValue = "NEW") val kitchenStatus: KitchenStatus = KitchenStatus.NEW,
    val startedAt: Long? = null,
    val readyAt: Long? = null,
)

@Entity(
    tableName = "bills",
    indices = [Index(value = ["fy", "billNo"], unique = true), Index(value = ["uuid"], unique = true), Index("status"), Index("createdAt"), Index("workPeriodId")],
)
data class Bill(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String,
    val fy: String,
    val billNo: Long,
    val billLabel: String,
    val orderType: OrderType,
    val tableLabel: String = "",
    val customerId: Long? = null,
    val customerName: String = "",
    val customerPhone: String = "",
    val customerGstin: String = "",
    val itemsGross: Long,
    val discount: Long,
    val discountLabel: String = "",
    val discountReason: String = "",
    val charges: Long,
    val taxable: Long,
    val cgst: Long,
    val sgst: Long,
    val igst: Long,
    val roundOff: Long,
    val total: Long,
    val ncValue: Long = 0,
    val itemsJson: String = "[]",
    val taxRowsJson: String = "[]",
    val chargesJson: String = "[]",
    val status: BillStatus = BillStatus.UNPAID,
    val voidReason: String = "",
    val voidBy: Long? = null,
    val voidAt: Long? = null,
    val printCount: Int = 0,
    val workPeriodId: Long,
    val createdBy: Long,
    val createdAt: Long,
    val settledAt: Long? = null,
    val deliveryPersonId: Long? = null,
    /** Swiggy / Zomato order id (aggregator bills only). */
    @ColumnInfo(defaultValue = "") val platformRef: String = "",
)

@Entity(tableName = "bill_orders", primaryKeys = ["billId", "orderId"], indices = [Index("orderId")])
data class BillOrder(val billId: Long, val orderId: Long)

@Entity(tableName = "payments", indices = [Index(value = ["uuid"], unique = true), Index("billId"), Index("createdAt"), Index("customerId")])
data class Payment(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String,
    val billId: Long,
    val mode: PayMode,
    val amount: Long,
    val reference: String = "",
    val customerId: Long? = null,
    val workPeriodId: Long,
    val createdBy: Long,
    val createdAt: Long,
)

@Entity(tableName = "customers", indices = [Index(value = ["phone"], unique = true), Index("isCredit"), Index("uuid")])
data class Customer(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val phone: String,
    val address: String = "",
    val gstin: String = "",
    val isCredit: Boolean = false,
    val creditLimit: Long = 0,
    val outstanding: Long = 0,
    val walletBalance: Long = 0,
    val active: Boolean = true,
    val createdAt: Long,
    /** When the customer agreed to receive messages (needed before WhatsApp messages). Null = not asked. */
    val msgConsentAt: Long? = null,
    /** The customer asked not to get any messages. Always wins over consent. */
    @ColumnInfo(defaultValue = "0") val msgOptOut: Boolean = false,
    /** Stable id shared with the cloud (local ids differ between devices). */
    @ColumnInfo(defaultValue = "") val uuid: String = java.util.UUID.randomUUID().toString(),
)

@Entity(tableName = "wallet_txns", indices = [Index("customerId"), Index("createdAt")])
data class WalletTxn(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val customerId: Long,
    val type: WalletTxnType,
    val amount: Long,          // signed: + credit to wallet, - spend
    val billId: Long? = null,
    val note: String = "",
    val createdBy: Long,
    val createdAt: Long,
)

@Entity(tableName = "expense_heads", indices = [Index("uuid")])
data class ExpenseHead(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val active: Boolean = true,
    /** Stable id shared with the cloud (local ids differ between devices). */
    @ColumnInfo(defaultValue = "") val uuid: String = java.util.UUID.randomUUID().toString(),
)

@Entity(tableName = "expense_vouchers", indices = [Index("headId"), Index("date"), Index(value = ["uuid"], unique = true)])
data class ExpenseVoucher(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String,
    val voucherNo: Long,
    val headId: Long,
    val date: Long,
    val amount: Long,
    val mode: PayMode,
    val paidTo: String = "",
    val note: String = "",
    val deleted: Boolean = false,
    val workPeriodId: Long? = null,
    val createdBy: Long,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(tableName = "stock_txns", indices = [Index("menuItemId"), Index("createdAt"), Index("type")])
data class StockTxn(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val menuItemId: Long,
    val type: StockTxnType,
    val qty: Long,             // signed
    val reason: String = "",
    val refId: Long? = null,
    val createdBy: Long,
    val createdAt: Long,
)

/** Double-entry journal row. Every business event writes a balanced set sharing [txnId]. */
@Entity(tableName = "ledger_entries", indices = [Index("txnId"), Index("account"), Index("date"), Index(value = ["refType", "refId"])])
data class LedgerEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val txnId: String,
    val date: Long,
    val account: String,
    val debit: Long = 0,
    val credit: Long = 0,
    val refType: String,
    val refId: Long,
    val narration: String = "",
)

@Entity(tableName = "audit_log", indices = [Index("at"), Index("action")])
data class AuditLog(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val at: Long,
    val userId: Long?,
    val userName: String,
    val approverId: Long? = null,
    val approverName: String = "",
    val action: String,
    val entity: String,
    val entityId: String,
    val details: String = "",
    val device: String = "",
)

@Entity(tableName = "print_jobs", indices = [Index("status"), Index("createdAt")])
data class PrintJob(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val printerId: Long?,
    val title: String,
    val docJson: String,
    val status: PrintStatus = PrintStatus.PENDING,
    val attempts: Int = 0,
    val lastError: String = "",
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(tableName = "number_sequences")
data class NumberSequence(
    @PrimaryKey val name: String,
    val next: Long,
)

/** Single row (id = 1). Trial start, activation key, and the clock guard. Never restored from a backup. */
@Entity(tableName = "license_state")
data class LicenseState(
    @PrimaryKey val id: Int = 1,
    val trialStartedAt: Long,
    val keyText: String? = null,
    val activatedAt: Long? = null,
    /** Highest (effective) time this device has seen; the clock must not go back past it. */
    val lastSeenAt: Long,
    /** Accepted backward clock corrections, so moving the date back can never extend a plan. */
    val clockOffsetMs: Long = 0,
)

/**
 * A computer/TV browser or waiter phone allowed to talk to this main device over the restaurant WiFi.
 * Only a hash of a browser's token is stored; a waiter phone's AES key is stored encrypted by the Android Keystore.
 * Device-only: never restored from a backup.
 */
@Entity(tableName = "paired_devices", indices = [Index(value = ["tokenHash"], unique = true)])
data class PairedDevice(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val kind: DeviceKind,
    val tokenHash: String,
    val keyEnc: String = "",
    val lastCounter: Long = 0,
    val createdAt: Long,
    val createdBy: Long?,
    val lastSeenAt: Long = 0,
    val lastIp: String = "",
    val revoked: Boolean = false,
)
