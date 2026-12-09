@file:UseSerializers(UuidSerializer::class)

package com.tellex.cloud.pos

import com.tellex.cloud.Db
import com.tellex.cloud.Scope
import com.tellex.cloud.Tx
import com.tellex.cloud.UuidSerializer
import com.tellex.cloud.json
import com.tellex.cloud.millis
import com.tellex.cloud.uuid
import com.tellex.pos.core.AddonPickDto
import com.tellex.pos.core.BillLine
import com.tellex.pos.core.ChargeLine
import com.tellex.pos.core.Perm
import com.tellex.pos.core.TaxRowDto
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.builtins.ListSerializer
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

// ---------------------------------------------------------------- what the POS screens show

@Serializable data class PricesDto(val dineIn: Long, val takeaway: Long? = null, val delivery: Long? = null, val swiggy: Long? = null, val zomato: Long? = null)

@Serializable data class SellCategory(val id: UUID, val name: String, val nameHi: String, val sortOrder: Int)
@Serializable data class SellItemDto(
    val id: UUID, val code: String, val name: String, val nameHi: String, val categoryId: UUID, val isVeg: Boolean, val prices: PricesDto,
    val taxBps: Int?, val available: Boolean, val trackStock: Boolean, val stockQty: Long, val sortOrder: Int, val addonGroupIds: List<UUID>,
)
@Serializable data class SellVariantDto(val id: UUID, val itemId: UUID, val name: String, val nameHi: String, val prices: PricesDto, val available: Boolean)
@Serializable data class SellAddonGroup(val id: UUID, val name: String, val nameHi: String, val minSelect: Int, val maxSelect: Int)
@Serializable data class SellAddon(val id: UUID, val groupId: UUID, val name: String, val nameHi: String, val price: Long, val isVeg: Boolean)
/** Everything the order screen needs to sell; [version] changes whenever any of it changes. */
@Serializable data class SellMenu(
    val version: Long, val categories: List<SellCategory>, val items: List<SellItemDto>, val variants: List<SellVariantDto>,
    val addonGroups: List<SellAddonGroup>, val addons: List<SellAddon>,
)

@Serializable data class OrderBrief(
    val id: UUID, val no: Long, val type: String, val tableId: UUID?, val status: String, val version: Int, val amount: Long, val itemCount: Int,
    val since: Long, val waiter: String, val customerName: String, val customerPhone: String, val platformRef: String, val billRequested: Boolean,
    val billId: UUID?, val billLabel: String?, val billTotal: Long?, val readyKots: Int, val openKots: Int,
)
@Serializable data class FloorTable(val id: UUID, val name: String, val areaId: UUID, val capacity: Int, val order: OrderBrief?)
@Serializable data class FloorArea(val id: UUID, val name: String)
@Serializable data class Floor(val serverTime: Long, val dayOpen: Boolean, val areas: List<FloorArea>, val tables: List<FloorTable>, val others: List<OrderBrief>)

@Serializable data class OrderItemDto(
    val id: UUID, val itemId: UUID?, val name: String, val nameHi: String, val variant: String, val addons: List<AddonPickDto>, val qty: Int,
    val unitPrice: Long, val isNc: Boolean, val note: String, val status: String, val cancelReason: String, val kotId: UUID?, val kotNo: Long?,
)
@Serializable data class KotDto(
    val id: UUID, val no: Long, val kitchen: String, val status: String, val kitchenStatus: String, val isNc: Boolean, val createdAt: Long,
    val by: String, val print: String?, val printLate: Boolean,
)
@Serializable data class OrderDto(
    val order: OrderBrief, val tableName: String?, val guests: Int, val note: String, val address: String, val riderId: UUID?, val customerId: UUID?,
    val items: List<OrderItemDto>, val kots: List<KotDto>,
)

@Serializable data class KitchenItem(val qty: Int, val name: String, val nameHi: String, val variant: String, val addons: List<String>, val note: String, val cancelled: Boolean)
@Serializable data class KitchenTicket(
    val id: UUID, val no: Long, val kitchenId: UUID?, val kitchen: String, val orderNo: Long, val type: String, val table: String?, val platformRef: String,
    val kitchenStatus: String, val isNc: Boolean, val createdAt: Long, val startedAt: Long?, val readyAt: Long?, val items: List<KitchenItem>,
)
@Serializable data class KitchenQueue(val serverTime: Long, val tickets: List<KitchenTicket>)

@Serializable data class BillBrief(
    val id: UUID, val label: String, val type: String, val table: String, val customer: String, val total: Long, val status: String, val offline: Boolean,
    val createdAt: Long, val paidModes: String,
)
@Serializable data class PaymentDto(val mode: String, val amount: Long, val reference: String, val at: Long)
@Serializable data class BillDto(
    val brief: BillBrief, val customerPhone: String, val customerGstin: String, val itemsGross: Long, val discount: Long, val discountLabel: String,
    val charges: List<ChargeLine>, val taxable: Long, val cgst: Long, val sgst: Long, val igst: Long, val roundOff: Long, val ncValue: Long,
    val lines: List<BillLine>, val taxRows: List<TaxRowDto>, val payments: List<PaymentDto>, val voidReason: String, val orderIds: List<UUID>,
    val print: List<JobStatus>,
)

/** Read-only screens of the POS. Each read is one transaction in the caller's outlet scope. */
class Screens(private val db: Db, private val jobs: PrintJobs) {

    private fun ResultSet.prices(p: String = "") = PricesDto(getLong("${p}p_dine"), nl("${p}p_take"), nl("${p}p_del"), nl("${p}p_swg"), nl("${p}p_zom"))

    suspend fun sellMenu(scope: Scope, outlet: UUID, business: UUID): SellMenu = db.tx(scope) {
        val version = one("""SELECT GREATEST(
                (SELECT COALESCE(MAX(extract(epoch FROM updated_at)), 0) FROM menu_items WHERE business_id = ?),
                (SELECT COALESCE(MAX(extract(epoch FROM updated_at)), 0) FROM menu_categories WHERE business_id = ?),
                (SELECT COALESCE(MAX(extract(epoch FROM updated_at)), 0) FROM item_variants WHERE business_id = ?),
                (SELECT COALESCE(MAX(extract(epoch FROM updated_at)), 0) FROM addon_groups WHERE business_id = ?),
                (SELECT COALESCE(MAX(extract(epoch FROM updated_at)), 0) FROM addons WHERE business_id = ?),
                (SELECT COALESCE(MAX(extract(epoch FROM updated_at)), 0) FROM outlet_item_settings WHERE outlet_id = ?),
                (SELECT COALESCE(MAX(extract(epoch FROM updated_at)), 0) FROM outlet_variant_settings WHERE outlet_id = ?)) * 1000""",
            business, business, business, business, business, outlet, outlet) { it.getDouble(1).toLong() } ?: 0L
        val links = query("SELECT item_id, group_id FROM item_addon_groups WHERE business_id = ? ORDER BY item_id, sort_order", business) { it.uuid("item_id")!! to it.uuid("group_id")!! }
            .groupBy({ it.first }, { it.second })
        val cats = query("SELECT id, name, name_hi, sort_order FROM menu_categories WHERE business_id = ? AND active ORDER BY sort_order, lower(name)", business) {
            SellCategory(it.uuid("id")!!, it.getString("name"), it.getString("name_hi"), it.getInt("sort_order"))
        }
        val items = query("""
            SELECT i.id, i.code, i.name, i.name_hi, i.category_id, i.is_veg, i.track_stock, i.sort_order,
                   COALESCE(s.tax_bps, i.tax_bps) AS tax_bps, COALESCE(s.stock_qty, 0) AS stock_qty, COALESCE(s.available, true) AS available,
                   COALESCE(s.price_dine_in, i.price_dine_in) AS p_dine, COALESCE(s.price_takeaway, i.price_takeaway) AS p_take,
                   COALESCE(s.price_delivery, i.price_delivery) AS p_del, COALESCE(s.price_swiggy, i.price_swiggy) AS p_swg,
                   COALESCE(s.price_zomato, i.price_zomato) AS p_zom
            FROM menu_items i JOIN menu_categories c ON c.id = i.category_id
            LEFT JOIN outlet_item_settings s ON s.item_id = i.id AND s.outlet_id = ?
            WHERE i.business_id = ? AND i.active AND c.active AND NOT COALESCE(s.hidden, false)
            ORDER BY c.sort_order, i.sort_order, lower(i.name)""", outlet, business) {
            val id = it.uuid("id")!!
            SellItemDto(id, it.getString("code"), it.getString("name"), it.getString("name_hi"), it.uuid("category_id")!!, it.getBoolean("is_veg"), it.prices(),
                it.ni("tax_bps"), it.getBoolean("available"), it.getBoolean("track_stock"), it.getLong("stock_qty"), it.getInt("sort_order"), links[id].orEmpty())
        }
        val variants = variants(outlet, items.map { it.id }).values.flatten().map {
            SellVariantDto(it.id, it.itemId, it.name, it.nameHi, PricesDto(it.prices.dineIn, it.prices.takeaway, it.prices.delivery, it.prices.swiggy, it.prices.zomato), it.sellable)
        }
        val groups = query("SELECT id, name, name_hi, min_select, max_select FROM addon_groups WHERE business_id = ? AND active ORDER BY sort_order, lower(name)", business) {
            SellAddonGroup(it.uuid("id")!!, it.getString("name"), it.getString("name_hi"), it.getInt("min_select"), it.getInt("max_select"))
        }
        val addons = query("SELECT id, group_id, name, name_hi, price, is_veg FROM addons WHERE business_id = ? AND active ORDER BY group_id, sort_order, id", business) {
            SellAddon(it.uuid("id")!!, it.uuid("group_id")!!, it.getString("name"), it.getString("name_hi"), it.getLong("price"), it.getBoolean("is_veg"))
        }
        SellMenu(version, cats, items, variants, groups, addons)
    }

    // ---------------------------------------------------------------- floor and orders

    private val briefSql = """
        SELECT o.id, o.order_no, o.type, o.table_id, o.status, o.version, o.created_at, o.customer_name, o.customer_phone, o.platform_ref,
               o.bill_requested_at IS NOT NULL AS bill_requested, o.bill_id, COALESCE(w.name, s.name, '') AS waiter,
               COALESCE((SELECT SUM(i.unit_price * i.qty) FROM order_items i WHERE i.order_id = o.id AND i.status = 'ACTIVE' AND NOT i.is_nc), 0) AS amount,
               COALESCE((SELECT SUM(i.qty) FROM order_items i WHERE i.order_id = o.id AND i.status = 'ACTIVE'), 0) AS item_count,
               (SELECT COUNT(*) FROM kots k WHERE k.order_id = o.id AND k.status = 'ACTIVE' AND k.kitchen_status = 'READY') AS ready_kots,
               (SELECT COUNT(*) FROM kots k WHERE k.order_id = o.id AND k.status = 'ACTIVE' AND k.kitchen_status IN ('NEW', 'PREPARING')) AS open_kots,
               b.bill_label, b.total AS bill_total
        FROM orders o LEFT JOIN staff w ON w.id = o.waiter_id LEFT JOIN staff s ON s.id = o.created_by LEFT JOIN bills b ON b.id = o.bill_id"""

    private fun ResultSet.brief() = OrderBrief(
        uuid("id")!!, getLong("order_no"), getString("type"), uuid("table_id"), getString("status"), getInt("version"), getLong("amount"), getInt("item_count"),
        getTimestamp("created_at").time, getString("waiter"), getString("customer_name"), getString("customer_phone"), getString("platform_ref"),
        getBoolean("bill_requested"), uuid("bill_id"), getString("bill_label"), nl("bill_total"), getInt("ready_kots"), getInt("open_kots"),
    )

    suspend fun floor(who: Who): Floor = db.tx(who.scope) {
        val out = who.outletId
        val dayOpen = one("SELECT 1 FROM work_periods WHERE outlet_id = ? AND closed_at IS NULL", out) { true } == true
        val running = query("$briefSql WHERE o.outlet_id = ? AND o.status IN ('OPEN', 'BILLED') ORDER BY o.created_at", out) { it.brief() }
        val byTable = running.filter { it.tableId != null }.associateBy { it.tableId }
        val areas = query("SELECT id, name FROM table_areas WHERE outlet_id = ? AND active ORDER BY sort_order, lower(name)", out) { FloorArea(it.uuid("id")!!, it.getString("name")) }
        val tables = query("SELECT id, name, area_id, capacity FROM dining_tables WHERE outlet_id = ? AND active ORDER BY sort_order, lower(name)", out) {
            val id = it.uuid("id")!!
            FloorTable(id, it.getString("name"), it.uuid("area_id")!!, it.getInt("capacity"), byTable[id])
        }
        Floor(System.currentTimeMillis(), dayOpen, areas, tables, running.filter { it.tableId == null })
    }

    suspend fun order(who: Who, orderId: UUID): OrderDto = db.tx(who.scope) {
        val brief = one("$briefSql WHERE o.id = ? AND o.outlet_id = ?", orderId, who.outletId) { it.brief() } ?: rule("Order not found.", "ऑर्डर नहीं मिला।")
        val (tableName, guests, note) = one("SELECT t.name, o.guests, o.note FROM orders o LEFT JOIN dining_tables t ON t.id = o.table_id WHERE o.id = ?", orderId) {
            Triple(it.getString(1), it.getInt(2), it.getString(3))
        }!!
        val (address, rider, customer) = one("SELECT delivery_address, delivery_person_id, customer_id FROM orders WHERE id = ?", orderId) {
            Triple(it.getString(1), it.uuid("delivery_person_id"), it.uuid("customer_id"))
        }!!
        val print = with(jobs) { statusIn(who.outletId, query("SELECT id FROM kots WHERE order_id = ?", orderId) { it.uuid("id")!! }) }
            .groupBy { it.refId }.mapValues { it.value.first() }
        val kots = query("""SELECT k.id, k.kot_no, COALESCE(kt.name, '') AS kitchen, k.status, k.kitchen_status, k.is_nc, k.created_at, COALESCE(s.name, '') AS by_name
                            FROM kots k LEFT JOIN kitchens kt ON kt.id = k.kitchen_id LEFT JOIN staff s ON s.id = k.created_by
                            WHERE k.order_id = ? ORDER BY k.kot_no""", orderId) {
            val id = it.uuid("id")!!
            val p = print[id.toString()]
            KotDto(id, it.getLong("kot_no"), it.getString("kitchen"), it.getString("status"), it.getString("kitchen_status"), it.getBoolean("is_nc"),
                it.getTimestamp("created_at").time, it.getString("by_name"), p?.status, p?.late == true)
        }
        val kotNo = kots.associate { it.id to it.no }
        val items = query("""SELECT id, menu_item_id, name, name_hi, variant_name, addons::text AS addons, qty, unit_price, is_nc, note, status, cancel_reason, kot_id
                             FROM order_items WHERE order_id = ? ORDER BY line_seq""", orderId) {
            val kot = it.uuid("kot_id")
            OrderItemDto(it.uuid("id")!!, it.uuid("menu_item_id"), it.getString("name"), it.getString("name_hi"), it.getString("variant_name"),
                addons(it.getString("addons")), it.getInt("qty"), it.getLong("unit_price"), it.getBoolean("is_nc"), it.getString("note"), it.getString("status"),
                it.getString("cancel_reason"), kot, kot?.let { k -> kotNo[k] })
        }
        OrderDto(brief, tableName, guests, note, address, rider, customer, items, kots)
    }

    // ---------------------------------------------------------------- kitchen screen

    /** Tickets the kitchen still has to cook or hand over (this open day, or the last 16 hours if no day is open). */
    suspend fun kitchen(scope: Scope, outlet: UUID, kitchenId: UUID?): KitchenQueue = db.tx(scope) {
        val tickets = query("""
            SELECT k.id, k.kot_no, k.kitchen_id, COALESCE(kt.name, 'Kitchen') AS kitchen, o.order_no, o.type, t.name AS table_name, o.platform_ref,
                   k.kitchen_status, k.is_nc, k.created_at, k.started_at, k.ready_at
            FROM kots k JOIN orders o ON o.id = k.order_id LEFT JOIN kitchens kt ON kt.id = k.kitchen_id LEFT JOIN dining_tables t ON t.id = o.table_id
            LEFT JOIN outlet_kitchens ok ON ok.outlet_id = k.outlet_id AND ok.kitchen_id = k.kitchen_id
            WHERE k.outlet_id = ? AND k.status = 'ACTIVE' AND k.kitchen_status <> 'SERVED' AND o.status <> 'CANCELLED'
              AND k.created_at > now() - interval '16 hours' AND COALESCE(ok.show_on_screen, true)
              AND (?::uuid IS NULL OR k.kitchen_id = ?::uuid)
            ORDER BY k.created_at LIMIT 200""", outlet, kitchenId, kitchenId) {
            listOf<Any?>(it.uuid("id"), it.getLong("kot_no"), it.uuid("kitchen_id"), it.getString("kitchen"), it.getLong("order_no"), it.getString("type"),
                it.getString("table_name"), it.getString("platform_ref"), it.getString("kitchen_status"), it.getBoolean("is_nc"), it.getTimestamp("created_at").time,
                it.millis("started_at"), it.millis("ready_at"))
        }
        val ids = tickets.map { it[0] as UUID }
        val items = if (ids.isEmpty()) emptyMap() else query("""SELECT kot_id, qty, name, name_hi, variant_name, addons::text AS addons, note, status
                                                              FROM order_items WHERE kot_id = ANY(?) ORDER BY line_seq""", uuids(ids)) {
            it.uuid("kot_id")!! to KitchenItem(it.getInt("qty"), it.getString("name"), it.getString("name_hi"), it.getString("variant_name"),
                addons(it.getString("addons")).map { a -> a.name }, it.getString("note"), it.getString("status") == "CANCELLED")
        }.groupBy({ it.first }, { it.second })
        KitchenQueue(System.currentTimeMillis(), tickets.map { r ->
            KitchenTicket(r[0] as UUID, r[1] as Long, r[2] as UUID?, r[3] as String, r[4] as Long, r[5] as String, r[6] as String?, r[7] as String,
                r[8] as String, r[9] as Boolean, r[10] as Long, r[11] as Long?, r[12] as Long?, items[r[0]].orEmpty())
        })
    }

    // ---------------------------------------------------------------- bills

    private val billBriefSql = """
        SELECT b.id, b.bill_label, b.order_type, b.table_label, b.customer_name, b.total, b.status, b.offline, b.created_at,
               COALESCE((SELECT string_agg(DISTINCT p.mode, '+') FROM payments p WHERE p.bill_id = b.id), '') AS modes
        FROM bills b"""

    private fun ResultSet.billBrief() = BillBrief(uuid("id")!!, getString("bill_label"), getString("order_type"), getString("table_label"),
        getString("customer_name"), getLong("total"), getString("status"), getBoolean("offline"), getTimestamp("created_at").time, getString("modes"))

    /** Bills made in [from, to), newest first. [status] = UNPAID / PAID / VOID or null for all. */
    suspend fun bills(who: Who, from: Instant, to: Instant, status: String?, q: String?): List<BillBrief> {
        if (!to.isAfter(from)) rule("Choose a valid date range.", "सही तारीख चुनें।")
        val support = who is Who.OnWeb && who.role == com.tellex.cloud.Roles.SUPPORT
        if (!support && !who.has(Perm.BILL_AND_PAY) && !who.has(Perm.VIEW_REPORTS)) throw com.tellex.cloud.denied("Your role cannot see bills.")
        val text = q?.trim()?.take(40)?.takeIf { it.isNotEmpty() }
        return db.tx(who.scope) {
            query("""$billBriefSql WHERE b.outlet_id = ? AND b.created_at >= ? AND b.created_at < ? AND (?::text IS NULL OR b.status = ?::text)
                     AND (?::text IS NULL OR b.bill_label ILIKE '%' || ?::text || '%' OR b.customer_phone LIKE '%' || ?::text || '%' OR b.customer_name ILIKE '%' || ?::text || '%')
                     ORDER BY b.created_at DESC LIMIT 1000""", who.outletId, from, to, status, status, text, text, text, text) { it.billBrief() }
        }
    }

    suspend fun bill(who: Who, billId: UUID): BillDto = db.tx(who.scope) {
        val dto = one("$billBriefSql WHERE b.id = ? AND b.outlet_id = ?", billId, who.outletId) { it.billBrief() } ?: rule("Bill not found.", "बिल नहीं मिला।")
        val pays = query("SELECT mode, amount, reference, created_at FROM payments WHERE bill_id = ? ORDER BY created_at, request_idx", billId) {
            PaymentDto(it.getString(1), it.getLong(2), it.getString(3), it.getTimestamp(4).time)
        }
        val orders = query("SELECT order_id FROM bill_orders WHERE bill_id = ?", billId) { it.uuid("order_id")!! }
        val print = with(jobs) { statusIn(who.outletId, listOf(billId)) }
        one("SELECT * FROM bills WHERE id = ?", billId) {
            BillDto(dto, it.getString("customer_phone"), it.getString("customer_gstin"), it.getLong("items_gross"), it.getLong("discount"), it.getString("discount_label"),
                json.decodeFromString(ListSerializer(ChargeLine.serializer()), it.getString("charge_lines")), it.getLong("taxable"), it.getLong("cgst"), it.getLong("sgst"),
                it.getLong("igst"), it.getLong("round_off"), it.getLong("nc_value"), json.decodeFromString(ListSerializer(BillLine.serializer()), it.getString("items")),
                json.decodeFromString(ListSerializer(TaxRowDto.serializer()), it.getString("tax_rows")), pays, it.getString("void_reason"), orders, print)
        }!!
    }

    private val addonList = ListSerializer(AddonPickDto.serializer())
    private fun addons(raw: String): List<AddonPickDto> = if (raw == "[]") emptyList() else runCatching { json.decodeFromString(addonList, raw) }.getOrDefault(emptyList())
}

internal fun ResultSet.nl(col: String): Long? = getLong(col).let { if (wasNull()) null else it }
internal fun ResultSet.ni(col: String): Int? = getInt(col).let { if (wasNull()) null else it }
