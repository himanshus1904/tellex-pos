@file:UseSerializers(com.tellex.cloud.UuidSerializer::class, com.tellex.cloud.InstantMillisSerializer::class)

package com.tellex.cloud.pos

import kotlinx.serialization.decodeFromString

import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

import com.tellex.cloud.Db
import com.tellex.cloud.Devices
import com.tellex.cloud.Tx
import com.tellex.cloud.queueItemToggle
import com.tellex.cloud.uuid
import com.tellex.pos.core.Bps
import com.tellex.pos.core.Csv
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.Validators
import java.util.UUID

// ---------------------------------------------------------------- inputs

/** Prices per order type in paise. Only dine-in is required; the others fall back (see PriceSet.forType). */
@Serializable data class Prices(val dineIn: Long, val takeaway: Long? = null, val delivery: Long? = null, val swiggy: Long? = null, val zomato: Long? = null)

/** An outlet's own prices; null = use the menu's price for that order type. */
@Serializable data class PriceOverride(val dineIn: Long? = null, val takeaway: Long? = null, val delivery: Long? = null, val swiggy: Long? = null, val zomato: Long? = null) {
    fun list() = listOf(dineIn, takeaway, delivery, swiggy, zomato)
}

@Serializable data class ItemIn(
    val id: UUID? = null, val code: String, val name: String, val nameHi: String = "", val categoryId: UUID, val kitchenId: UUID? = null,
    val isVeg: Boolean = true, val taxBps: Int? = null, val prices: Prices, val trackStock: Boolean = false, val lowStockAlert: Long = 0,
    val sortOrder: Int = 0, val active: Boolean = true,
)

@Serializable data class VariantIn(val id: UUID? = null, val itemId: UUID, val name: String, val nameHi: String = "", val prices: Prices, val sortOrder: Int = 0, val active: Boolean = true)
@Serializable data class AddonGroupIn(val id: UUID? = null, val name: String, val nameHi: String = "", val minSelect: Int = 0, val maxSelect: Int = 1, val sortOrder: Int = 0, val active: Boolean = true)
@Serializable data class AddonIn(val id: UUID? = null, val groupId: UUID, val name: String, val nameHi: String = "", val price: Long = 0, val isVeg: Boolean = true, val sortOrder: Int = 0, val active: Boolean = true)

/** What one outlet changes on a shared item. */
@Serializable data class ItemOverrideIn(val itemId: UUID, val hidden: Boolean = false, val prices: PriceOverride = PriceOverride(), val taxBps: Int? = null, val kitchenId: UUID? = null)

@Serializable data class PrinterIn(
    val id: UUID? = null, val name: String, val connection: String, val address: String, val port: Int = 9100, val paperMm: Int = 80,
    val stationDeviceId: UUID? = null, val isBillPrinter: Boolean = false, val active: Boolean = true,
)

@Serializable data class TableIn(val id: UUID? = null, val areaId: UUID, val name: String, val capacity: Int = 4, val sortOrder: Int = 0, val active: Boolean = true)

@Serializable data class MenuImportRow(val line: Int, val code: String, val name: String, val category: String, val error: String?)
@Serializable data class MenuImportRes(val added: Int, val rows: List<MenuImportRow>) {
    val errors get() = rows.filter { it.error != null }
}

// ---------------------------------------------------------------- views

@Serializable data class KitchenRow(val id: UUID, val name: String, val sortOrder: Int, val active: Boolean, val printerId: UUID?, val printKot: Boolean, val showOnScreen: Boolean)
@Serializable data class CategoryRow(val id: UUID, val name: String, val nameHi: String, val kitchenId: UUID?, val sortOrder: Int, val active: Boolean)
@Serializable data class ItemRow(
    val id: UUID, val code: String, val name: String, val nameHi: String, val categoryId: UUID, val kitchenId: UUID?, val isVeg: Boolean,
    val taxBps: Int?, val prices: Prices, val trackStock: Boolean, val lowStockAlert: Long, val sortOrder: Int, val active: Boolean,
    // this outlet
    val available: Boolean, val hidden: Boolean, val priceOverride: PriceOverride, val taxOverride: Int?, val kitchenOverride: UUID?, val stockQty: Long,
    val addonGroupIds: List<UUID>,
)
@Serializable data class VariantRow(val id: UUID, val itemId: UUID, val name: String, val nameHi: String, val prices: Prices, val sortOrder: Int, val active: Boolean,
                      val available: Boolean, val priceOverride: PriceOverride)
@Serializable data class AddonGroupRow(val id: UUID, val name: String, val nameHi: String, val minSelect: Int, val maxSelect: Int, val sortOrder: Int, val active: Boolean)
@Serializable data class AddonOptionRow(val id: UUID, val groupId: UUID, val name: String, val nameHi: String, val price: Long, val isVeg: Boolean, val sortOrder: Int, val active: Boolean)
@Serializable data class MenuAdmin(
    val kitchens: List<KitchenRow>, val categories: List<CategoryRow>, val items: List<ItemRow>, val variants: List<VariantRow>,
    val addonGroups: List<AddonGroupRow>, val addons: List<AddonOptionRow>,
)
@Serializable data class PrinterRow(val id: UUID, val name: String, val connection: String, val address: String, val port: Int, val paperMm: Int,
                      val stationDeviceId: UUID?, val stationName: String, val isBillPrinter: Boolean, val active: Boolean)
@Serializable data class AreaRow(val id: UUID, val name: String, val sortOrder: Int, val active: Boolean)
@Serializable data class TableRow(val id: UUID, val areaId: UUID, val name: String, val capacity: Int, val sortOrder: Int, val active: Boolean)
@Serializable data class RiderRow(val id: UUID, val name: String, val phone: String, val active: Boolean)

/**
 * Restaurant setup (ported from MasterRepository): the shared menu (kitchens, categories, items, sizes, add-ons),
 * each outlet's overrides, printers, floor and delivery staff, the menu CSV import and the sample menu.
 * Every change is checked against MANAGE_MASTERS, audited, and pings the "menu" / "floor" screens.
 */
class Setup(private val db: Db, private val devices: Devices, private val events: PosEvents = PosEvents.None) {

    companion object {
        val CONNECTIONS = setOf("NETWORK", "BLUETOOTH", "WINDOWS")
        private val CODE = Regex("^[A-Z0-9_-]{1,20}$")
        private val MAC = Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")

        private fun okPrice(v: Long?) = v == null || v in 1..Money.MAX_PAISE
        fun checkPrices(p: Prices) {
            if (p.dineIn !in 1..Money.MAX_PAISE) rule("Enter a valid price.", "सही कीमत लिखें।")
            if (!listOf(p.takeaway, p.delivery, p.swiggy, p.zomato).all(::okPrice)) rule("A takeaway / delivery / online price is not valid.", "टेकअवे / डिलीवरी / ऑनलाइन कीमत सही नहीं है।")
        }
        fun checkTax(bps: Int?) { if (bps != null && bps !in 0..2800) rule("GST must be 0–28%.", "GST 0–28% हो।") }
        fun cleanCode(raw: String) = raw.trim().uppercase()
    }

    /** Runs a setup change: permission, the change, its audit row and the screen ping, in one transaction. */
    private suspend fun <T> change(who: Who, action: String, entity: String, topic: String, block: Tx.() -> Pair<T, String>): T = db.tx(who.scope) {
        authorize(devices, who, Perm.MANAGE_MASTERS)
        val (id, details) = block()
        posAudit(who, action, entity, id ?: "", details)
        events.changed(this, who.outletId, topic)
        id
    }

    private fun Tx.ownedBy(table: String, id: UUID, business: UUID): Boolean {
        require(table in setOf("kitchens", "menu_categories", "menu_items", "item_variants", "addon_groups", "addons"))
        return one("SELECT 1 FROM $table WHERE id = ? AND business_id = ?", id, business) { true } == true
    }

    private fun Tx.requireKitchen(id: UUID?, business: UUID) { if (id != null && !ownedBy("kitchens", id, business)) rule("Kitchen not found.", "किचन नहीं मिला।") }
    private fun Tx.requireItem(id: UUID, business: UUID) { if (!ownedBy("menu_items", id, business)) rule("Item not found.", "आइटम नहीं मिला।") }

    // ================================================================ shared menu

    suspend fun saveKitchen(who: Who, id: UUID?, name: String, sortOrder: Int = 0, active: Boolean = true): UUID {
        val n = Validators.cleanName(name, 30)
        if (n.isEmpty()) rule("Enter kitchen name.", "किचन का नाम लिखें।")
        return change(who, "KITCHEN_SAVE", "kitchen", "menu") {
            if (active) one("SELECT 1 FROM kitchens WHERE business_id = ? AND lower(name) = lower(?) AND active AND id IS DISTINCT FROM ?", who.businessId, n, id) { true }
                ?.let { rule("A kitchen with this name already exists.", "इस नाम का किचन पहले से है।") }
            val kid = if (id == null) one("INSERT INTO kitchens(business_id, name, sort_order, active) VALUES (?, ?, ?, ?) RETURNING id", who.businessId, n, sortOrder, active) { it.uuid("id")!! }!!
            else {
                if (update("UPDATE kitchens SET name = ?, sort_order = ?, active = ?, updated_at = now() WHERE id = ? AND business_id = ?", n, sortOrder, active, id, who.businessId) == 0)
                    rule("Kitchen not found.", "किचन नहीं मिला।")
                id
            }
            kid to "$n active=$active"
        }
    }

    /** Which printer prints this kitchen's KOTs at [who]'s outlet, and whether it shows on the kitchen screen. */
    suspend fun setOutletKitchen(who: Who, kitchenId: UUID, printerId: UUID?, printKot: Boolean, showOnScreen: Boolean) {
        change(who, "OUTLET_KITCHEN_SAVE", "kitchen", "menu") {
            requireKitchen(kitchenId, who.businessId)
            if (printerId != null && one("SELECT 1 FROM printers WHERE id = ? AND outlet_id = ? AND active", printerId, who.outletId) { true } == null)
                rule("Printer not found.", "प्रिंटर नहीं मिला।")
            if (!printKot && !showOnScreen) rule("Print the KOT or show it on the kitchen screen (or both).", "KOT प्रिंट करें या किचन स्क्रीन पर दिखाएँ (या दोनों)।")
            update("""INSERT INTO outlet_kitchens(outlet_id, kitchen_id, printer_id, print_kot, show_on_screen) VALUES (?, ?, ?, ?, ?)
                      ON CONFLICT (outlet_id, kitchen_id) DO UPDATE SET printer_id = EXCLUDED.printer_id, print_kot = EXCLUDED.print_kot,
                      show_on_screen = EXCLUDED.show_on_screen, updated_at = now()""", who.outletId, kitchenId, printerId, printKot, showOnScreen)
            kitchenId to "printer=$printerId print=$printKot screen=$showOnScreen"
        }
    }

    suspend fun saveCategory(who: Who, id: UUID?, name: String, nameHi: String = "", kitchenId: UUID? = null, sortOrder: Int = 0, active: Boolean = true): UUID {
        val n = Validators.cleanName(name, 40)
        if (n.isEmpty()) rule("Enter category name.", "कैटेगरी का नाम लिखें।")
        return change(who, "CATEGORY_SAVE", "category", "menu") {
            requireKitchen(kitchenId, who.businessId)
            if (active) one("SELECT 1 FROM menu_categories WHERE business_id = ? AND lower(name) = lower(?) AND active AND id IS DISTINCT FROM ?", who.businessId, n, id) { true }
                ?.let { rule("A category with this name already exists.", "इस नाम की कैटेगरी पहले से है।") }
            val cid = if (id == null) one("INSERT INTO menu_categories(business_id, name, name_hi, kitchen_id, sort_order, active) VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
                who.businessId, n, nameHi.trim().take(40), kitchenId, sortOrder, active) { it.uuid("id")!! }!!
            else {
                if (update("UPDATE menu_categories SET name = ?, name_hi = ?, kitchen_id = ?, sort_order = ?, active = ?, updated_at = now() WHERE id = ? AND business_id = ?",
                        n, nameHi.trim().take(40), kitchenId, sortOrder, active, id, who.businessId) == 0) rule("Category not found.", "कैटेगरी नहीं मिली।")
                id
            }
            cid to "$n active=$active"
        }
    }

    private fun cleanItem(i: ItemIn): ItemIn {
        val x = i.copy(code = cleanCode(i.code), name = Validators.cleanName(i.name, 60), nameHi = i.nameHi.trim().take(60))
        if (!CODE.matches(x.code)) rule("Item code must be 1–20 letters or numbers.", "आइटम कोड 1–20 अक्षर या अंक का हो।")
        if (x.name.isEmpty()) rule("Enter item name.", "आइटम का नाम लिखें।")
        checkPrices(x.prices); checkTax(x.taxBps)
        if (x.lowStockAlert !in 0..1_000_000) rule("Enter a valid low-stock alert.", "सही लो-स्टॉक अलर्ट लिखें।")
        return x
    }

    /** Create or edit a shared menu item. Stock is never set here (only through stock entries). */
    suspend fun saveItem(who: Who, input: ItemIn): UUID {
        val i = cleanItem(input)
        return change(who, "ITEM_SAVE", "menu_item", "menu") {
            one("SELECT 1 FROM menu_categories WHERE id = ? AND business_id = ?", i.categoryId, who.businessId) { true } ?: rule("Choose a category.", "कैटेगरी चुनें।")
            requireKitchen(i.kitchenId, who.businessId)
            // codes stay unique even for switched-off items: online orders find items by code
            one("SELECT name FROM menu_items WHERE business_id = ? AND lower(code) = lower(?) AND id IS DISTINCT FROM ?", who.businessId, i.code, i.id) { it.getString(1) }
                ?.let { rule("Item code ${i.code} is already used by $it.", "आइटम कोड ${i.code} पहले से $it में है।") }
            val p = i.prices
            if (i.id == null) {
                val id = one("""INSERT INTO menu_items(business_id, code, name, name_hi, category_id, kitchen_id, is_veg, tax_bps, price_dine_in, price_takeaway,
                                price_delivery, price_swiggy, price_zomato, track_stock, low_stock_alert, sort_order, active)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
                    who.businessId, i.code, i.name, i.nameHi, i.categoryId, i.kitchenId, i.isVeg, i.taxBps, p.dineIn, p.takeaway, p.delivery, p.swiggy, p.zomato,
                    i.trackStock, i.lowStockAlert, i.sortOrder, i.active) { it.uuid("id")!! }!!
                id to "${i.code} ${i.name} ${Money.plain(p.dineIn)}"
            } else {
                val old = one("SELECT name, price_dine_in FROM menu_items WHERE id = ? AND business_id = ? FOR UPDATE", i.id, who.businessId) {
                    it.getString(1) to it.getLong(2)
                } ?: rule("Item not found.", "आइटम नहीं मिला।")
                update("""UPDATE menu_items SET code = ?, name = ?, name_hi = ?, category_id = ?, kitchen_id = ?, is_veg = ?, tax_bps = ?, price_dine_in = ?,
                          price_takeaway = ?, price_delivery = ?, price_swiggy = ?, price_zomato = ?, track_stock = ?, low_stock_alert = ?, sort_order = ?,
                          active = ?, updated_at = now() WHERE id = ?""",
                    i.code, i.name, i.nameHi, i.categoryId, i.kitchenId, i.isVeg, i.taxBps, p.dineIn, p.takeaway, p.delivery, p.swiggy, p.zomato,
                    i.trackStock, i.lowStockAlert, i.sortOrder, i.active, i.id)
                i.id to "${old.first}:${Money.plain(old.second)} -> ${i.name}:${Money.plain(p.dineIn)} active=${i.active}"
            }
        }
    }

    suspend fun saveVariant(who: Who, v: VariantIn): UUID {
        val n = Validators.cleanName(v.name, 30)
        if (n.isEmpty()) rule("Enter the size name (e.g. Half, Full).", "साइज़ का नाम लिखें (जैसे हाफ़, फ़ुल)।")
        if (v.prices.dineIn !in 1..Money.MAX_PAISE || !listOf(v.prices.takeaway, v.prices.delivery, v.prices.swiggy, v.prices.zomato).all(::okPrice))
            rule("Enter a valid price for this size.", "इस साइज़ की सही कीमत लिखें।")
        return change(who, "VARIANT_SAVE", "item_variant", "menu") {
            requireItem(v.itemId, who.businessId)
            one("SELECT 1 FROM item_variants WHERE item_id = ? AND lower(name) = lower(?) AND active AND id IS DISTINCT FROM ?", v.itemId, n, v.id) { true }
                ?.let { rule("This item already has a size called $n.", "इस आइटम में $n साइज़ पहले से है।") }
            val p = v.prices
            val id = if (v.id == null) one("""INSERT INTO item_variants(business_id, item_id, name, name_hi, price_dine_in, price_takeaway, price_delivery, price_swiggy,
                                             price_zomato, sort_order, active) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
                who.businessId, v.itemId, n, v.nameHi.trim().take(30), p.dineIn, p.takeaway, p.delivery, p.swiggy, p.zomato, v.sortOrder, v.active) { it.uuid("id")!! }!!
            else {
                if (update("""UPDATE item_variants SET name = ?, name_hi = ?, price_dine_in = ?, price_takeaway = ?, price_delivery = ?, price_swiggy = ?, price_zomato = ?,
                              sort_order = ?, active = ?, updated_at = now() WHERE id = ? AND item_id = ? AND business_id = ?""",
                        n, v.nameHi.trim().take(30), p.dineIn, p.takeaway, p.delivery, p.swiggy, p.zomato, v.sortOrder, v.active, v.id, v.itemId, who.businessId) == 0)
                    rule("Size not found.", "साइज़ नहीं मिला।")
                v.id
            }
            id to "item=${v.itemId} $n ${Money.plain(p.dineIn)} active=${v.active}"
        }
    }

    suspend fun saveAddonGroup(who: Who, g: AddonGroupIn): UUID {
        val n = Validators.cleanName(g.name, 40)
        if (n.isEmpty()) rule("Enter the group name (e.g. Extra toppings).", "ग्रुप का नाम लिखें (जैसे एक्स्ट्रा टॉपिंग)।")
        if (g.minSelect !in 0..20 || g.maxSelect !in 0..20 || (g.maxSelect > 0 && g.minSelect > g.maxSelect))
            rule("Minimum must be 0–20 and not more than the maximum (0 = no limit).", "न्यूनतम 0–20 हो और अधिकतम से ज़्यादा न हो (0 = कोई सीमा नहीं)।")
        return change(who, "ADDON_GROUP_SAVE", "addon_group", "menu") {
            val id = if (g.id == null) one("INSERT INTO addon_groups(business_id, name, name_hi, min_select, max_select, sort_order, active) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id",
                who.businessId, n, g.nameHi.trim().take(40), g.minSelect, g.maxSelect, g.sortOrder, g.active) { it.uuid("id")!! }!!
            else {
                if (update("UPDATE addon_groups SET name = ?, name_hi = ?, min_select = ?, max_select = ?, sort_order = ?, active = ?, updated_at = now() WHERE id = ? AND business_id = ?",
                        n, g.nameHi.trim().take(40), g.minSelect, g.maxSelect, g.sortOrder, g.active, g.id, who.businessId) == 0) rule("Group not found.", "ग्रुप नहीं मिला।")
                g.id
            }
            id to "$n min=${g.minSelect} max=${g.maxSelect} active=${g.active}"
        }
    }

    suspend fun saveAddon(who: Who, a: AddonIn): UUID {
        val n = Validators.cleanName(a.name, 40)
        if (n.isEmpty()) rule("Enter the add-on name.", "ऐड-ऑन का नाम लिखें।")
        if (a.price !in 0..Money.MAX_PAISE) rule("Enter a valid price (0 for free).", "सही कीमत लिखें (मुफ़्त के लिए 0)।")
        return change(who, "ADDON_SAVE", "addon", "menu") {
            if (!ownedBy("addon_groups", a.groupId, who.businessId)) rule("Group not found.", "ग्रुप नहीं मिला।")
            val id = if (a.id == null) one("INSERT INTO addons(business_id, group_id, name, name_hi, price, is_veg, sort_order, active) VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
                who.businessId, a.groupId, n, a.nameHi.trim().take(40), a.price, a.isVeg, a.sortOrder, a.active) { it.uuid("id")!! }!!
            else {
                if (update("UPDATE addons SET group_id = ?, name = ?, name_hi = ?, price = ?, is_veg = ?, sort_order = ?, active = ?, updated_at = now() WHERE id = ? AND business_id = ?",
                        a.groupId, n, a.nameHi.trim().take(40), a.price, a.isVeg, a.sortOrder, a.active, a.id, who.businessId) == 0) rule("Add-on not found.", "ऐड-ऑन नहीं मिला।")
                a.id
            }
            id to "group=${a.groupId} $n ${Money.plain(a.price)} active=${a.active}"
        }
    }

    /** Which add-on groups are offered with an item, in this order. */
    suspend fun setItemGroups(who: Who, itemId: UUID, groupIds: List<UUID>) {
        val ids = groupIds.distinct()
        if (ids.size > 20) rule("At most 20 add-on groups per item.", "एक आइटम पर ज़्यादा से ज़्यादा 20 ऐड-ऑन ग्रुप।")
        change(who, "ITEM_ADDON_GROUPS", "menu_item", "menu") {
            requireItem(itemId, who.businessId)
            ids.forEach { if (!ownedBy("addon_groups", it, who.businessId)) rule("Group not found.", "ग्रुप नहीं मिला।") }
            update("DELETE FROM item_addon_groups WHERE item_id = ?", itemId)
            if (ids.isNotEmpty()) batch("INSERT INTO item_addon_groups(item_id, group_id, business_id, sort_order) VALUES (?, ?, ?, ?)",
                ids.mapIndexed { i, g -> arrayOf(itemId, g, who.businessId, i) })
            itemId to "groups=${ids.size}"
        }
    }

    // ================================================================ this outlet's changes to the shared menu

    /** Price, GST, kitchen and visibility of an item at [who]'s outlet. Stock and availability are kept. */
    suspend fun setOutletItem(who: Who, o: ItemOverrideIn) {
        if (!o.prices.list().all(::okPrice)) rule("Enter a valid price.", "सही कीमत लिखें।")
        checkTax(o.taxBps)
        change(who, "OUTLET_ITEM_SAVE", "menu_item", "menu") {
            requireItem(o.itemId, who.businessId)
            requireKitchen(o.kitchenId, who.businessId)
            val p = o.prices
            update("""INSERT INTO outlet_item_settings(outlet_id, item_id, hidden, price_dine_in, price_takeaway, price_delivery, price_swiggy, price_zomato, tax_bps, kitchen_id)
                      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                      ON CONFLICT (outlet_id, item_id) DO UPDATE SET hidden = EXCLUDED.hidden, price_dine_in = EXCLUDED.price_dine_in,
                        price_takeaway = EXCLUDED.price_takeaway, price_delivery = EXCLUDED.price_delivery, price_swiggy = EXCLUDED.price_swiggy,
                        price_zomato = EXCLUDED.price_zomato, tax_bps = EXCLUDED.tax_bps, kitchen_id = EXCLUDED.kitchen_id, updated_at = now()""",
                who.outletId, o.itemId, o.hidden, p.dineIn, p.takeaway, p.delivery, p.swiggy, p.zomato, o.taxBps, o.kitchenId)
            o.itemId to "hidden=${o.hidden} price=${p.dineIn?.let(Money::plain) ?: "menu"} tax=${o.taxBps ?: "menu"}"
        }
    }

    suspend fun setOutletVariant(who: Who, variantId: UUID, available: Boolean, prices: PriceOverride) {
        if (!prices.list().all(::okPrice)) rule("Enter a valid price.", "सही कीमत लिखें।")
        change(who, "OUTLET_VARIANT_SAVE", "item_variant", "menu") {
            if (!ownedBy("item_variants", variantId, who.businessId)) rule("Size not found.", "साइज़ नहीं मिला।")
            update("""INSERT INTO outlet_variant_settings(outlet_id, variant_id, available, price_dine_in, price_takeaway, price_delivery, price_swiggy, price_zomato)
                      VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                      ON CONFLICT (outlet_id, variant_id) DO UPDATE SET available = EXCLUDED.available, price_dine_in = EXCLUDED.price_dine_in,
                        price_takeaway = EXCLUDED.price_takeaway, price_delivery = EXCLUDED.price_delivery, price_swiggy = EXCLUDED.price_swiggy,
                        price_zomato = EXCLUDED.price_zomato, updated_at = now()""",
                who.outletId, variantId, available, prices.dineIn, prices.takeaway, prices.delivery, prices.swiggy, prices.zomato)
            variantId to "available=$available"
        }
    }

    /**
     * Out of stock today / back in stock. The counter does this during service, so a cashier may too (as on the
     * tablet); online platforms are told by the online-orders worker through the "menu" ping.
     */
    suspend fun setAvailable(who: Who, itemId: UUID, available: Boolean) = db.tx(who.scope) {
        if (!who.has(Perm.MANAGE_MASTERS) && !who.has(Perm.BILL_AND_PAY)) authorize(devices, who, Perm.MANAGE_MASTERS)
        requireItem(itemId, who.businessId)
        update("""INSERT INTO outlet_item_settings(outlet_id, item_id, available) VALUES (?, ?, ?)
                  ON CONFLICT (outlet_id, item_id) DO UPDATE SET available = EXCLUDED.available, updated_at = now()""", who.outletId, itemId, available)
        posAudit(who, if (available) "ITEM_IN_STOCK" else "ITEM_OUT_OF_STOCK", "menu_item", itemId)
        // the same switch turns the item on or off on Zomato / Swiggy
        queueItemToggle(who.outletId, listOf(itemId), available, who.name)
        events.changed(this, who.outletId, "menu")
    }

    // ================================================================ printers, floor, riders (this outlet)

    suspend fun savePrinter(who: Who, p: PrinterIn): UUID {
        val n = Validators.cleanName(p.name, 30)
        if (n.isEmpty()) rule("Enter printer name.", "प्रिंटर का नाम लिखें।")
        if (p.connection !in CONNECTIONS) rule("Choose how the printer is connected.", "प्रिंटर कैसे जुड़ा है, चुनें।")
        val addr = when (p.connection) {
            "NETWORK" -> p.address.trim().also { if (!Validators.isValidIpv4(it)) rule("Enter a valid IP address like 192.168.1.100", "सही IP पता लिखें, जैसे 192.168.1.100") }
            "BLUETOOTH" -> p.address.trim().uppercase().also { if (!MAC.matches(it)) rule("Choose a paired Bluetooth printer.", "पेयर किया हुआ ब्लूटूथ प्रिंटर चुनें।") }
            else -> p.address.trim().also { if (it.isEmpty() || it.length > 120 || it.any { c -> c.isISOControl() }) rule("Choose the printer installed on the computer.", "कंप्यूटर पर लगा प्रिंटर चुनें।") }
        }
        if (p.port !in 1..65535) rule("Port must be 1–65535.", "पोर्ट 1–65535 हो।")
        if (p.paperMm != 58 && p.paperMm != 80) rule("Paper width must be 58 mm or 80 mm.", "पेपर की चौड़ाई 58 mm या 80 mm हो।")
        return change(who, "PRINTER_SAVE", "printer", "print") {
            if (p.stationDeviceId != null) {
                val kind = one("SELECT kind FROM devices WHERE id = ? AND outlet_id = ? AND revoked_at IS NULL", p.stationDeviceId, who.outletId) { it.getString(1) }
                    ?: rule("The print station device was not found.", "प्रिंट करने वाला डिवाइस नहीं मिला।")
                val wanted = if (p.connection == "WINDOWS") setOf("PRINTER") else setOf("COUNTER", "MAIN")
                if (kind !in wanted) rule(
                    if (p.connection == "WINDOWS") "A computer printer is printed by the DineX print helper. Choose the helper." else "Network and Bluetooth printers are printed by an Android counter. Choose the counter.",
                    if (p.connection == "WINDOWS") "कंप्यूटर प्रिंटर डाइनएक्स प्रिंट हेल्पर से छपता है। हेल्पर चुनें।" else "नेटवर्क और ब्लूटूथ प्रिंटर Android काउंटर से छपते हैं। काउंटर चुनें।")
                // a computer printer must be one the helper found on that computer (the helper checks again before printing)
                if (p.connection == "WINDOWS") {
                    val found = one("SELECT local_printers::text FROM devices WHERE id = ?", p.stationDeviceId) { it.getString(1) }
                        ?.let { runCatching { kotlinx.serialization.json.Json.decodeFromString<List<String>>(it) }.getOrNull() }.orEmpty()
                    if (found.isNotEmpty() && found.none { it.equals(addr, ignoreCase = true) })
                        rule("That printer is not on the helper's computer. Choose one of its printers.", "यह प्रिंटर हेल्पर वाले कंप्यूटर पर नहीं है। उसके प्रिंटरों में से चुनें।")
                }
            }
            val id = if (p.id == null) one("""INSERT INTO printers(outlet_id, name, connection, address, port, paper_mm, station_device_id, is_bill_printer, active)
                                               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
                who.outletId, n, p.connection, addr, p.port, p.paperMm, p.stationDeviceId, p.isBillPrinter && p.active, p.active) { it.uuid("id")!! }!!
            else {
                if (update("""UPDATE printers SET name = ?, connection = ?, address = ?, port = ?, paper_mm = ?, station_device_id = ?, is_bill_printer = ?, active = ?,
                              updated_at = now() WHERE id = ? AND outlet_id = ?""",
                        n, p.connection, addr, p.port, p.paperMm, p.stationDeviceId, p.isBillPrinter && p.active, p.active, p.id, who.outletId) == 0)
                    rule("Printer not found.", "प्रिंटर नहीं मिला।")
                if (!p.active) update("UPDATE outlet_kitchens SET printer_id = NULL, updated_at = now() WHERE outlet_id = ? AND printer_id = ?", who.outletId, p.id)
                p.id
            }
            if (p.isBillPrinter && p.active) update("UPDATE printers SET is_bill_printer = false, updated_at = now() WHERE outlet_id = ? AND id <> ? AND is_bill_printer", who.outletId, id)
            id to "$n ${p.connection} $addr ${p.paperMm}mm bill=${p.isBillPrinter}"
        }
    }

    suspend fun saveArea(who: Who, id: UUID?, name: String, sortOrder: Int = 0, active: Boolean = true): UUID {
        val n = Validators.cleanName(name, 30)
        if (n.isEmpty()) rule("Enter area name.", "एरिया का नाम लिखें।")
        return change(who, "AREA_SAVE", "area", "floor") {
            if (active) one("SELECT 1 FROM table_areas WHERE outlet_id = ? AND lower(name) = lower(?) AND active AND id IS DISTINCT FROM ?", who.outletId, n, id) { true }
                ?.let { rule("An area with this name already exists.", "इस नाम का एरिया पहले से है।") }
            if (!active && id != null && one("""SELECT 1 FROM dining_tables t JOIN orders o ON o.table_id = t.id AND o.status = 'OPEN'
                                                WHERE t.area_id = ? LIMIT 1""", id) { true } == true)
                rule("A table in this area has a running order. Close it first.", "इस एरिया की एक टेबल पर ऑर्डर चल रहा है। पहले उसे बंद करें।")
            val aid = if (id == null) one("INSERT INTO table_areas(outlet_id, name, sort_order, active) VALUES (?, ?, ?, ?) RETURNING id", who.outletId, n, sortOrder, active) { it.uuid("id")!! }!!
            else {
                if (update("UPDATE table_areas SET name = ?, sort_order = ?, active = ? WHERE id = ? AND outlet_id = ?", n, sortOrder, active, id, who.outletId) == 0)
                    rule("Area not found.", "एरिया नहीं मिला।")
                if (!active) update("UPDATE dining_tables SET active = false WHERE area_id = ?", id)
                id
            }
            aid to "$n active=$active"
        }
    }

    private fun Tx.requireArea(who: Who, areaId: UUID) {
        one("SELECT 1 FROM table_areas WHERE id = ? AND outlet_id = ? AND active", areaId, who.outletId) { true } ?: rule("Choose an area.", "एरिया चुनें।")
    }

    suspend fun saveTable(who: Who, t: TableIn): UUID {
        val n = Validators.cleanName(t.name, 12)
        if (n.isEmpty()) rule("Enter table name.", "टेबल का नाम लिखें।")
        return change(who, "TABLE_SAVE", "table", "floor") {
            requireArea(who, t.areaId)
            if (t.active) one("SELECT name FROM dining_tables WHERE outlet_id = ? AND lower(name) = lower(?) AND active AND id IS DISTINCT FROM ?", who.outletId, n, t.id) { it.getString(1) }
                ?.let { rule("Table $it already exists.", "टेबल $it पहले से है।") }
            val id = if (t.id == null) one("INSERT INTO dining_tables(outlet_id, area_id, name, capacity, sort_order, active) VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
                who.outletId, t.areaId, n, t.capacity.coerceIn(1, 50), t.sortOrder, t.active) { it.uuid("id")!! }!!
            else {
                // the table row is locked first, so an order cannot start on it while it is being switched off
                one("SELECT 1 FROM dining_tables WHERE id = ? AND outlet_id = ? FOR UPDATE", t.id, who.outletId) { true } ?: rule("Table not found.", "टेबल नहीं मिली।")
                if (!t.active && one("SELECT 1 FROM orders WHERE table_id = ? AND status = 'OPEN'", t.id) { true } == true)
                    rule("This table has a running order. Close it first.", "इस टेबल पर ऑर्डर चल रहा है। पहले उसे बंद करें।")
                update("UPDATE dining_tables SET area_id = ?, name = ?, capacity = ?, sort_order = ?, active = ? WHERE id = ?", t.areaId, n, t.capacity.coerceIn(1, 50), t.sortOrder, t.active, t.id)
                t.id
            }
            id to "$n active=${t.active}"
        }
    }

    /** Adds tables named [prefix][from]..[prefix][from+count-1] to an area. Refuses if any name is already used. */
    suspend fun addTables(who: Who, areaId: UUID, prefix: String, from: Int, count: Int): Int {
        if (count !in 1..100) rule("Add between 1 and 100 tables.", "1 से 100 टेबल जोड़ें।")
        if (from !in 0..9999) rule("Start number must be 0–9999.", "शुरुआती नंबर 0–9999 हो।")
        val p = prefix.trim().replace(Regex("\\s+"), " ")
        val names = (from until from + count).map { "$p$it" }
        if (names.any { it.length > 12 }) rule("Table names can be at most 12 characters.", "टेबल का नाम ज़्यादा से ज़्यादा 12 अक्षर का हो।")
        return change(who, "TABLES_BULK_ADD", "area", "floor") {
            requireArea(who, areaId)
            val taken = query("SELECT name FROM dining_tables WHERE outlet_id = ? AND active AND lower(name) = ANY(?)", who.outletId,
                c.createArrayOf("text", names.map { it.lowercase() }.toTypedArray())) { it.getString(1) }
            if (taken.isNotEmpty()) rule("These tables already exist: ${taken.sorted().joinToString(", ")}", "ये टेबल पहले से हैं: ${taken.sorted().joinToString(", ")}")
            batch("INSERT INTO dining_tables(outlet_id, area_id, name, sort_order) VALUES (?, ?, ?, ?)",
                names.mapIndexed { i, n -> arrayOf(who.outletId, areaId, n, from + i) })
            count to "${names.first()}..${names.last()}"
        }
    }

    suspend fun saveRider(who: Who, id: UUID?, name: String, phone: String, active: Boolean = true): UUID {
        val n = Validators.cleanName(name, 40)
        if (n.isEmpty()) rule("Enter name.", "नाम लिखें।")
        val ph = phone.trim()
        if (ph.isNotEmpty() && !Validators.isValidIndianMobile(ph)) rule("Enter a valid 10-digit mobile number.", "सही 10 अंकों का मोबाइल नंबर लिखें।")
        return change(who, "DELIVERY_PERSON_SAVE", "delivery_person", "floor") {
            val rid = if (id == null) one("INSERT INTO delivery_persons(outlet_id, name, phone, active) VALUES (?, ?, ?, ?) RETURNING id", who.outletId, n, ph, active) { it.uuid("id")!! }!!
            else {
                if (update("UPDATE delivery_persons SET name = ?, phone = ?, active = ? WHERE id = ? AND outlet_id = ?", n, ph, active, id, who.outletId) == 0)
                    rule("Delivery person not found.", "डिलीवरी वाला नहीं मिला।")
                id
            }
            rid to "$n active=$active"
        }
    }

    // ================================================================ reading

    suspend fun menu(who: Who): MenuAdmin = db.tx(who.scope) {
        val b = who.businessId; val o = who.outletId
        fun prices(r: java.sql.ResultSet, p: String = "") = Prices(r.getLong("${p}price_dine_in"), r.nl("${p}price_takeaway"), r.nl("${p}price_delivery"), r.nl("${p}price_swiggy"), r.nl("${p}price_zomato"))
        fun over(r: java.sql.ResultSet) = PriceOverride(r.nl("o_dine_in"), r.nl("o_takeaway"), r.nl("o_delivery"), r.nl("o_swiggy"), r.nl("o_zomato"))
        val links = query("SELECT item_id, group_id FROM item_addon_groups WHERE business_id = ? ORDER BY item_id, sort_order", b) { it.uuid("item_id")!! to it.uuid("group_id")!! }
            .groupBy({ it.first }, { it.second })
        MenuAdmin(
            kitchens = query("""SELECT k.id, k.name, k.sort_order, k.active, ok.printer_id, COALESCE(ok.print_kot, true) AS print_kot, COALESCE(ok.show_on_screen, true) AS show_on_screen
                                FROM kitchens k LEFT JOIN outlet_kitchens ok ON ok.kitchen_id = k.id AND ok.outlet_id = ? WHERE k.business_id = ? ORDER BY k.sort_order, lower(k.name)""", o, b) {
                KitchenRow(it.uuid("id")!!, it.getString("name"), it.getInt("sort_order"), it.getBoolean("active"), it.uuid("printer_id"), it.getBoolean("print_kot"), it.getBoolean("show_on_screen"))
            },
            categories = query("SELECT id, name, name_hi, kitchen_id, sort_order, active FROM menu_categories WHERE business_id = ? ORDER BY sort_order, lower(name)", b) {
                CategoryRow(it.uuid("id")!!, it.getString("name"), it.getString("name_hi"), it.uuid("kitchen_id"), it.getInt("sort_order"), it.getBoolean("active"))
            },
            items = query("""SELECT m.*, COALESCE(s.available, true) AS o_available, COALESCE(s.hidden, false) AS o_hidden, s.price_dine_in AS o_dine_in,
                                    s.price_takeaway AS o_takeaway, s.price_delivery AS o_delivery, s.price_swiggy AS o_swiggy, s.price_zomato AS o_zomato,
                                    s.tax_bps AS o_tax, s.kitchen_id AS o_kitchen, COALESCE(s.stock_qty, 0) AS o_stock
                             FROM menu_items m LEFT JOIN outlet_item_settings s ON s.item_id = m.id AND s.outlet_id = ?
                             WHERE m.business_id = ? ORDER BY m.sort_order, lower(m.name)""", o, b) {
                val id = it.uuid("id")!!
                ItemRow(id, it.getString("code"), it.getString("name"), it.getString("name_hi"), it.uuid("category_id")!!, it.uuid("kitchen_id"), it.getBoolean("is_veg"),
                    it.ni("tax_bps"), prices(it), it.getBoolean("track_stock"), it.getLong("low_stock_alert"), it.getInt("sort_order"), it.getBoolean("active"),
                    it.getBoolean("o_available"), it.getBoolean("o_hidden"), over(it), it.ni("o_tax"), it.uuid("o_kitchen"), it.getLong("o_stock"), links[id].orEmpty())
            },
            variants = query("""SELECT v.*, COALESCE(s.available, true) AS o_available, s.price_dine_in AS o_dine_in, s.price_takeaway AS o_takeaway,
                                       s.price_delivery AS o_delivery, s.price_swiggy AS o_swiggy, s.price_zomato AS o_zomato
                                FROM item_variants v LEFT JOIN outlet_variant_settings s ON s.variant_id = v.id AND s.outlet_id = ?
                                WHERE v.business_id = ? ORDER BY v.item_id, v.sort_order""", o, b) {
                VariantRow(it.uuid("id")!!, it.uuid("item_id")!!, it.getString("name"), it.getString("name_hi"), prices(it), it.getInt("sort_order"), it.getBoolean("active"),
                    it.getBoolean("o_available"), over(it))
            },
            addonGroups = query("SELECT * FROM addon_groups WHERE business_id = ? ORDER BY sort_order, lower(name)", b) {
                AddonGroupRow(it.uuid("id")!!, it.getString("name"), it.getString("name_hi"), it.getInt("min_select"), it.getInt("max_select"), it.getInt("sort_order"), it.getBoolean("active"))
            },
            addons = query("SELECT * FROM addons WHERE business_id = ? ORDER BY group_id, sort_order, lower(name)", b) {
                AddonOptionRow(it.uuid("id")!!, it.uuid("group_id")!!, it.getString("name"), it.getString("name_hi"), it.getLong("price"), it.getBoolean("is_veg"), it.getInt("sort_order"), it.getBoolean("active"))
            },
        )
    }

    suspend fun printers(who: Who): List<PrinterRow> = db.tx(who.scope) {
        query("""SELECT p.*, COALESCE(d.name, '') AS station FROM printers p LEFT JOIN devices d ON d.id = p.station_device_id
                 WHERE p.outlet_id = ? ORDER BY p.active DESC, lower(p.name)""", who.outletId) {
            PrinterRow(it.uuid("id")!!, it.getString("name"), it.getString("connection"), it.getString("address"), it.getInt("port"), it.getInt("paper_mm"),
                it.uuid("station_device_id"), it.getString("station"), it.getBoolean("is_bill_printer"), it.getBoolean("active"))
        }
    }

    suspend fun floor(who: Who): Pair<List<AreaRow>, List<TableRow>> = db.tx(who.scope) {
        query("SELECT id, name, sort_order, active FROM table_areas WHERE outlet_id = ? ORDER BY sort_order, lower(name)", who.outletId) {
            AreaRow(it.uuid("id")!!, it.getString("name"), it.getInt("sort_order"), it.getBoolean("active"))
        } to query("SELECT id, area_id, name, capacity, sort_order, active FROM dining_tables WHERE outlet_id = ? ORDER BY sort_order, lower(name)", who.outletId) {
            TableRow(it.uuid("id")!!, it.uuid("area_id")!!, it.getString("name"), it.getInt("capacity"), it.getInt("sort_order"), it.getBoolean("active"))
        }
    }

    suspend fun riders(who: Who): List<RiderRow> = db.tx(who.scope) {
        query("SELECT id, name, phone, active FROM delivery_persons WHERE outlet_id = ? ORDER BY active DESC, lower(name)", who.outletId) {
            RiderRow(it.uuid("id")!!, it.getString("name"), it.getString("phone"), it.getBoolean("active"))
        }
    }

    // ================================================================ menu CSV import

    /**
     * Columns: code, name, hindi_name, category, veg (Y/N), price, takeaway_price, delivery_price, swiggy_price,
     * zomato_price, gst_percent, track_stock (Y/N). With [apply] = false only checks. Saves all rows or none; creates
     * missing categories. Existing codes are refused (edit those items instead).
     */
    suspend fun importMenu(who: Who, text: String, apply: Boolean): MenuImportRes {
        val lines = Csv.lines(text)
        if (lines.isEmpty()) return MenuImportRes(0, listOf(MenuImportRow(0, "", "", "", "The file has no items.")))
        if (lines.size > 3001) return MenuImportRes(0, listOf(MenuImportRow(0, "", "", "", "At most 3000 items per file.")))
        val start = if (lines[0].lowercase().startsWith("code")) 1 else 0
        val seen = HashSet<String>()
        class Parsed(val row: MenuImportRow, val item: ItemIn?)
        val parsed = lines.drop(start).mapIndexed { idx, raw ->
            val n = idx + start + 1
            val c = Csv.split(raw)
            fun col(i: Int) = c.getOrNull(i)?.trim().orEmpty()
            fun price(i: Int): Long? = col(i).takeIf { it.isNotEmpty() }?.let { Money.parse(it) ?: -1 }
            val code = cleanCode(col(0)); val cat = Validators.cleanName(col(3), 40); val name = Validators.cleanName(col(1), 60)
            var err = when {
                c.size < 6 -> "Too few columns"
                cat.isEmpty() -> "Category missing"
                !seen.add(code.lowercase()) -> "Code $code is in the file more than once"
                listOf(5, 6, 7, 8, 9).any { price(it) == -1L } -> "Invalid price"
                col(10).isNotEmpty() && Bps.parse(col(10)) == null -> "Invalid GST %"
                else -> null
            }
            val item = if (err != null) null else try {
                cleanItem(ItemIn(code = code, name = name, nameHi = col(2), categoryId = UUID(0, 0), isVeg = !col(4).equals("N", true),
                    taxBps = col(10).takeIf { it.isNotEmpty() }?.let { Bps.parse(it) },
                    prices = Prices(price(5) ?: 0, price(6), price(7), price(8), price(9)), trackStock = col(11).equals("Y", true), sortOrder = n))
            } catch (e: com.tellex.pos.core.PosError) { err = e.msg.en; null }
            Parsed(MenuImportRow(n, code, name, cat, err), item)
        }
        return db.tx(who.scope) {
            authorize(devices, who, Perm.MANAGE_MASTERS)
            val codes = parsed.mapNotNull { it.item?.code?.lowercase() }
            val taken = if (codes.isEmpty()) emptyMap() else query("SELECT lower(code), name FROM menu_items WHERE business_id = ? AND lower(code) = ANY(?)", who.businessId,
                c.createArrayOf("text", codes.toTypedArray())) { it.getString(1) to it.getString(2) }.toMap()
            val rows = parsed.map { p -> taken[p.row.code.lowercase()]?.let { p.row.copy(error = "Code already exists ($it)") } ?: p.row }
            if (!apply || rows.any { it.error != null }) return@tx MenuImportRes(0, rows)
            val cats = HashMap<String, UUID>()
            query("SELECT id, lower(name) FROM menu_categories WHERE business_id = ? AND active", who.businessId) { cats[it.getString(2)] = it.uuid("id")!! }
            parsed.forEach { p ->
                val i = p.item!!
                val cid = cats.getOrPut(p.row.category.lowercase()) {
                    one("INSERT INTO menu_categories(business_id, name, sort_order) VALUES (?, ?, ?) RETURNING id", who.businessId, p.row.category, cats.size + 1) { it.uuid("id")!! }!!
                }
                val pr = i.prices
                update("""INSERT INTO menu_items(business_id, code, name, name_hi, category_id, is_veg, tax_bps, price_dine_in, price_takeaway, price_delivery,
                          price_swiggy, price_zomato, track_stock, sort_order) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    who.businessId, i.code, i.name, i.nameHi, cid, i.isVeg, i.taxBps, pr.dineIn, pr.takeaway, pr.delivery, pr.swiggy, pr.zomato, i.trackStock, i.sortOrder)
            }
            posAudit(who, "ITEMS_BULK_IMPORT", "menu_item", "bulk", "${parsed.size} items")
            events.changed(this, who.outletId, "menu")
            MenuImportRes(parsed.size, rows)
        }
    }

    // ================================================================ first run

    /** Starting set for a new outlet: one kitchen, an area with [tables] tables, and (if [withMenu]) a sample North Indian menu. */
    suspend fun seedSample(who: Who, withMenu: Boolean, tables: Int) {
        change(who, "SAMPLE_DATA", "outlet", "menu") {
            if (one("SELECT 1 FROM menu_items WHERE business_id = ? LIMIT 1", who.businessId) { true } == true && withMenu)
                rule("This restaurant already has a menu.", "इस रेस्टोरेंट का मेनू पहले से है।")
            fun kitchen(name: String, sort: Int) = one("SELECT id FROM kitchens WHERE business_id = ? AND lower(name) = lower(?) AND active", who.businessId, name) { it.uuid("id") }
                ?: one("INSERT INTO kitchens(business_id, name, sort_order) VALUES (?, ?, ?) RETURNING id", who.businessId, name, sort) { it.uuid("id")!! }!!
            val main = kitchen("Main Kitchen", 1)
            if (tables > 0 && one("SELECT 1 FROM dining_tables WHERE outlet_id = ? AND active LIMIT 1", who.outletId) { true } == null) {
                val area = one("INSERT INTO table_areas(outlet_id, name, sort_order) VALUES (?, 'Main Hall', 1) RETURNING id", who.outletId) { it.uuid("id")!! }!!
                batch("INSERT INTO dining_tables(outlet_id, area_id, name, sort_order) VALUES (?, ?, ?, ?)", (1..tables.coerceAtMost(100)).map { arrayOf(who.outletId, area, "T$it", it) })
            }
            if (withMenu) {
                val tandoor = kitchen("Tandoor", 2); val bar = kitchen("Beverages", 3)
                data class S(val cat: String, val hi: String, val k: UUID, val items: List<Triple<String, String, Pair<Int, Boolean>>>)
                val sample = listOf(
                    S("Starters", "स्टार्टर", tandoor, listOf(Triple("Paneer Tikka", "पनीर टिक्का", 240 to true), Triple("Chicken Tikka", "चिकन टिक्का", 280 to false), Triple("Veg Spring Roll", "वेज स्प्रिंग रोल", 160 to true), Triple("Chicken 65", "चिकन 65", 260 to false))),
                    S("Main Course", "मेन कोर्स", main, listOf(Triple("Dal Makhani", "दाल मखनी", 220 to true), Triple("Paneer Butter Masala", "पनीर बटर मसाला", 260 to true), Triple("Butter Chicken", "बटर चिकन", 320 to false), Triple("Kadai Veg", "कड़ाही वेज", 220 to true), Triple("Dal Tadka", "दाल तड़का", 180 to true))),
                    S("Breads", "रोटी", tandoor, listOf(Triple("Tandoori Roti", "तंदूरी रोटी", 25 to true), Triple("Butter Naan", "बटर नान", 50 to true), Triple("Garlic Naan", "गार्लिक नान", 70 to true), Triple("Lachha Paratha", "लच्छा पराठा", 60 to true))),
                    S("Rice", "चावल", main, listOf(Triple("Jeera Rice", "जीरा राइस", 150 to true), Triple("Veg Biryani", "वेज बिरयानी", 220 to true), Triple("Chicken Biryani", "चिकन बिरयानी", 280 to false))),
                    S("Beverages", "पेय", bar, listOf(Triple("Masala Chai", "मसाला चाय", 30 to true), Triple("Sweet Lassi", "मीठी लस्सी", 80 to true), Triple("Fresh Lime Soda", "फ्रेश लाइम सोडा", 70 to true), Triple("Mineral Water", "पानी की बोतल", 20 to true))),
                    S("Desserts", "मिठाई", main, listOf(Triple("Gulab Jamun (2 pc)", "गुलाब जामुन", 70 to true), Triple("Ice Cream", "आइसक्रीम", 90 to true))),
                )
                var code = 1
                sample.forEachIndexed { ci, s ->
                    val cid = one("INSERT INTO menu_categories(business_id, name, name_hi, kitchen_id, sort_order) VALUES (?, ?, ?, ?, ?) RETURNING id",
                        who.businessId, s.cat, s.hi, s.k, ci + 1) { it.uuid("id")!! }!!
                    batch("INSERT INTO menu_items(business_id, code, name, name_hi, category_id, is_veg, price_dine_in, sort_order) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        s.items.mapIndexed { ii, (name, hi, pv) -> arrayOf(who.businessId, (code++).toString(), name, hi, cid, pv.second, pv.first * 100L, ii) })
                }
            }
            who.outletId to "menu=$withMenu tables=$tables"
        }
    }
}

