package com.tellex.pos.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

// ---------------------------------------------------------------- Cloud sync groundwork

/**
 * Change log for cloud upload, written by database triggers (see [SyncSchema]) only while cloud sync is on.
 * Device-only. [rowKey] is the row's primary key as text ("12", or "3:7" for two-column keys).
 */
@Entity(tableName = "sync_log", indices = [Index("tbl")])
data class SyncLog(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val tbl: String,
    val rowKey: String,
    val op: String,
    val at: Long,
)

/** Single row (id = 1). Device-only. */
@Entity(tableName = "sync_state")
data class SyncState(
    @PrimaryKey val id: Int = 1,
    val enabled: Boolean = false,
    val cloudUrl: String = "",
    val outletId: String = "",
    val deviceTokenEnc: String = "",
    /** Highest [SyncLog.seq] the cloud has confirmed storing. */
    val confirmedSeq: Long = 0,
    /** History upload done (first switch-on uploads everything once). */
    val backfillDone: Boolean = false,
    val lastPushAt: Long = 0,
    val lastPullAt: Long = 0,
    val lastError: String = "",
    val updatedAt: Long = 0,
    /** This device's generation for the outlet (from the cloud); newer generations always win. */
    @ColumnInfo(defaultValue = "0") val epoch: Int = 0,
    /** Open full-upload snapshot id ("" = none). */
    @ColumnInfo(defaultValue = "") val snapshot: String = "",
    @ColumnInfo(defaultValue = "") val outletName: String = "",
    /** Last portal change applied. */
    @ColumnInfo(defaultValue = "0") val changesAfter: Long = 0,
    /** Position in the cloud's online-order feed (v2.1). */
    @ColumnInfo(defaultValue = "") val onlineCursor: String = "",
    /** Add-ons switched on for this outlet by Tellex, comma separated (e.g. "RECON,AI"), from the cloud hello. v2.3 */
    @ColumnInfo(defaultValue = "") val addons: String = "",
)

@Dao
interface SyncDao {
    @Query("SELECT * FROM sync_state WHERE id = 1") suspend fun state(): SyncState?
    @Query("SELECT * FROM sync_state WHERE id = 1") fun stateFlow(): Flow<SyncState?>
    @Upsert suspend fun upsertState(s: SyncState)
    @Query("SELECT * FROM sync_log WHERE seq > :after ORDER BY seq LIMIT :limit") suspend fun after(after: Long, limit: Int): List<SyncLog>
    @Query("SELECT COUNT(*) FROM sync_log WHERE seq > :after") fun pendingFlow(after: Long): Flow<Int>
    @Query("SELECT MAX(seq) FROM sync_log") fun maxSeqFlow(): Flow<Long?>
    @Query("SELECT COUNT(*) FROM sync_log WHERE seq > :after") suspend fun pending(after: Long): Int
    @Query("DELETE FROM sync_log WHERE seq <= :upTo") suspend fun trim(upTo: Long)
    @Query("DELETE FROM sync_log") suspend fun clear()
}

// ---------------------------------------------------------------- Online order payouts (reconciliation, level 1)

enum class CycleType { WEEKLY, DAILY, EVERY_N_DAYS }

/** How and when an aggregator pays this restaurant. One row per platform ("ZOMATO", "SWIGGY"). */
@Entity(tableName = "settlement_cycles")
data class SettlementCycle(
    @PrimaryKey val platform: String,
    val type: CycleType = CycleType.WEEKLY,
    /** Weekly: first day of the order window, 1 = Monday … 7 = Sunday. */
    val windowStartDay: Int = 1,
    /** Weekly: payout weekday after the window ends (1–7); daily / every-N: days after the window ends. */
    val payoutDay: Int = 4,
    val everyNDays: Int = 7,
    /** EVERY_N_DAYS windows are counted from this date (epoch day). */
    val anchorEpochDay: Long = 0,
    /** Payout falling on Sunday moves to Monday. */
    val skipSunday: Boolean = true,
    val updatedAt: Long = 0,
)

enum class CommissionBase { AFTER_DISCOUNT_BEFORE_TAX, GROSS_WITH_TAX }

/** The restaurant's agreed rates with one aggregator, valid from [effectiveFrom] (epoch day). Never hard-coded. */
@Entity(tableName = "rate_cards", indices = [Index(value = ["platform", "effectiveFrom"], unique = true)])
data class RateCard(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val platform: String,
    val effectiveFrom: Long,
    val commissionBps: Int = 0,
    val commissionBase: CommissionBase = CommissionBase.AFTER_DISCOUNT_BEFORE_TAX,
    val commissionOnPackaging: Boolean = true,
    /** Payment gateway / collection fee, on the order value including taxes. */
    val paymentFeeBps: Int = 0,
    /** Fixed fee per delivered order, paise. */
    val fixedFeePerOrder: Long = 0,
    val gstOnFeesBps: Int = 1800,
    /** Income-tax TDS (s.194-O), on order value less taxes. */
    val tdsBps: Int = 10,
    /** GST TCS (s.52). Zero for food orders where the platform pays GST under s.9(5). */
    val tcsBps: Int = 0,
    /** Platform collects and pays the 5% GST on food (s.9(5)), so it is not paid out to the restaurant. */
    val platformPaysGst: Boolean = true,
    val tolerancePerOrder: Long = 100,
    val tolerancePerPayout: Long = 1000,
    val updatedAt: Long = 0,
)

/** A payout the restaurant received (or recorded) for one settlement window. Posts one balanced journal. */
@Entity(tableName = "payout_receipts", indices = [Index(value = ["platform", "windowStart"]), Index("receivedOn")])
data class PayoutReceipt(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(defaultValue = "") val uuid: String = java.util.UUID.randomUUID().toString(),
    val platform: String,
    /** Window as epoch days, inclusive. */
    val windowStart: Long,
    val windowEnd: Long,
    val receivedOn: Long,
    val received: Long,
    val commission: Long = 0,
    val fees: Long = 0,
    val gstOnFees: Long = 0,
    val tds: Long = 0,
    val tcs: Long = 0,
    /** GST on the food the platform deposited itself (s.9(5)). */
    val gstByPlatform: Long = 0,
    val other: Long = 0,
    val utr: String = "",
    val note: String = "",
    val expectedAtRecord: Long = 0,
    val voided: Boolean = false,
    val createdBy: Long,
    val createdAt: Long,
) {
    /** Amount this receipt clears from the platform's receivable account. */
    val cleared: Long get() = received + commission + fees + gstOnFees + tds + tcs + gstByPlatform + other
}

/** One aggregator bill as the settlement maths needs it. */
data class AggBillRow(
    val id: Long, val billLabel: String, val platformRef: String, val orderType: OrderType, val status: BillStatus,
    val itemsGross: Long, val discount: Long, val charges: Long, val taxable: Long, val tax: Long, val total: Long,
    val createdAt: Long, val settledAt: Long?,
)

@Dao
interface PayoutDao {
    @Query("SELECT * FROM settlement_cycles") fun cyclesFlow(): Flow<List<SettlementCycle>>
    @Query("SELECT * FROM settlement_cycles WHERE platform = :platform") suspend fun cycle(platform: String): SettlementCycle?
    @Upsert suspend fun upsertCycle(c: SettlementCycle)

    @Query("SELECT * FROM rate_cards WHERE platform = :platform ORDER BY effectiveFrom DESC") fun rateCardsFlow(platform: String): Flow<List<RateCard>>
    @Query("SELECT * FROM rate_cards WHERE platform = :platform ORDER BY effectiveFrom DESC") suspend fun rateCards(platform: String): List<RateCard>
    @Upsert suspend fun upsertRateCard(r: RateCard): Long
    @Query("DELETE FROM rate_cards WHERE id = :id") suspend fun deleteRateCard(id: Long)

    @Insert suspend fun insertReceipt(r: PayoutReceipt): Long
    @Update suspend fun updateReceipt(r: PayoutReceipt)
    @Query("SELECT * FROM payout_receipts WHERE id = :id") suspend fun receipt(id: Long): PayoutReceipt?
    @Query("SELECT * FROM payout_receipts WHERE platform = :platform AND voided = 0 ORDER BY windowStart DESC") fun receiptsFlow(platform: String): Flow<List<PayoutReceipt>>
    @Query("SELECT * FROM payout_receipts WHERE platform = :platform AND voided = 0 AND windowStart = :windowStart") suspend fun receiptsFor(platform: String, windowStart: Long): List<PayoutReceipt>

    @Query("""SELECT id, billLabel, platformRef, orderType, status, itemsGross, discount, charges, taxable, (cgst + sgst + igst) AS tax, total, createdAt, settledAt
              FROM bills WHERE orderType = :platform AND createdAt BETWEEN :from AND :to ORDER BY createdAt""")
    suspend fun aggregatorBills(platform: String, from: Long, to: Long): List<AggBillRow>
    @Query("SELECT COUNT(*) FROM orders WHERE type = :platform AND status = 'CANCELLED' AND billId IS NULL AND createdAt BETWEEN :from AND :to")
    suspend fun cancelledUnbilled(platform: String, from: Long, to: Long): Int
}

// ---------------------------------------------------------------- Variants and add-ons

/** A size or variant of a menu item (Half / Full, Regular / Large). Its price replaces the item's price. */
@Entity(tableName = "item_variants", indices = [Index("menuItemId"), Index("uuid")])
data class ItemVariant(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val menuItemId: Long,
    val name: String,
    val nameHi: String = "",
    val priceDineIn: Long,
    val priceTakeaway: Long? = null,
    val priceDelivery: Long? = null,
    val priceSwiggy: Long? = null,
    val priceZomato: Long? = null,
    val sortOrder: Int = 0,
    val active: Boolean = true,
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

/** A list of add-ons the customer chooses from (Extra toppings, choose 0–3). */
@Entity(tableName = "addon_groups", indices = [Index("uuid")])
data class AddonGroup(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val nameHi: String = "",
    val minSelect: Int = 0,
    val maxSelect: Int = 1,
    val sortOrder: Int = 0,
    val active: Boolean = true,
    @ColumnInfo(defaultValue = "") val uuid: String = java.util.UUID.randomUUID().toString(),
)

@Entity(tableName = "addons", indices = [Index("groupId"), Index("uuid")])
data class Addon(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val groupId: Long,
    val name: String,
    val nameHi: String = "",
    /** Price per unit of the item, paise (0 = free choice). */
    val price: Long = 0,
    val isVeg: Boolean = true,
    val sortOrder: Int = 0,
    val active: Boolean = true,
    @ColumnInfo(defaultValue = "") val uuid: String = java.util.UUID.randomUUID().toString(),
)

@Entity(tableName = "item_addon_groups", primaryKeys = ["menuItemId", "groupId"], indices = [Index("groupId")])
data class ItemAddonGroup(val menuItemId: Long, val groupId: Long, val sortOrder: Int = 0)

/** An add-on as chosen on an order line (frozen copy). */
@Serializable
data class AddonPick(val id: Long, val name: String, val price: Long, val nameHi: String = "")

@Dao
interface OptionDao {
    @Query("SELECT * FROM item_variants ORDER BY menuItemId, sortOrder, id") fun variantsFlow(): Flow<List<ItemVariant>>
    @Query("SELECT * FROM item_variants WHERE menuItemId = :itemId ORDER BY sortOrder, id") suspend fun variants(itemId: Long): List<ItemVariant>
    @Query("SELECT * FROM item_variants WHERE active = 1 ORDER BY menuItemId, sortOrder, id") suspend fun activeVariants(): List<ItemVariant>
    @Query("SELECT * FROM item_variants WHERE id = :id") suspend fun variant(id: Long): ItemVariant?
    @Upsert suspend fun upsertVariant(v: ItemVariant): Long

    @Query("SELECT * FROM addon_groups ORDER BY sortOrder, name") fun groupsFlow(): Flow<List<AddonGroup>>
    @Query("SELECT * FROM addon_groups WHERE id = :id") suspend fun group(id: Long): AddonGroup?
    @Query("SELECT * FROM addon_groups WHERE active = 1 ORDER BY sortOrder, name") suspend fun activeGroups(): List<AddonGroup>
    @Upsert suspend fun upsertGroup(g: AddonGroup): Long

    @Query("SELECT * FROM addons ORDER BY groupId, sortOrder, id") fun addonsFlow(): Flow<List<Addon>>
    @Query("SELECT * FROM addons WHERE groupId = :groupId ORDER BY sortOrder, id") suspend fun addons(groupId: Long): List<Addon>
    @Query("SELECT * FROM addons WHERE active = 1 ORDER BY groupId, sortOrder, id") suspend fun activeAddons(): List<Addon>
    @Query("SELECT * FROM addons WHERE id IN (:ids)") suspend fun addonsByIds(ids: List<Long>): List<Addon>
    @Upsert suspend fun upsertAddon(a: Addon): Long

    @Query("SELECT * FROM item_addon_groups ORDER BY menuItemId, sortOrder") fun linksFlow(): Flow<List<ItemAddonGroup>>
    @Query("SELECT * FROM item_addon_groups WHERE menuItemId = :itemId ORDER BY sortOrder") suspend fun links(itemId: Long): List<ItemAddonGroup>
    @Query("SELECT * FROM item_addon_groups ORDER BY menuItemId, sortOrder") suspend fun allLinks(): List<ItemAddonGroup>
    @Insert suspend fun insertLinks(l: List<ItemAddonGroup>)
    @Query("DELETE FROM item_addon_groups WHERE menuItemId = :itemId") suspend fun clearLinks(itemId: Long)
    @Delete suspend fun deleteLink(l: ItemAddonGroup)
}
