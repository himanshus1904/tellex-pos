package com.tellex.pos.data.repo

import androidx.room.withTransaction
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.PosError
import com.tellex.pos.core.Validators
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.Addon
import com.tellex.pos.data.db.AddonGroup
import com.tellex.pos.data.db.ItemAddonGroup
import com.tellex.pos.data.db.ItemVariant
import com.tellex.pos.data.db.Category
import com.tellex.pos.data.db.DeliveryPerson
import com.tellex.pos.data.db.DiningTable
import com.tellex.pos.data.db.Kitchen
import com.tellex.pos.data.db.MenuItem
import com.tellex.pos.data.db.Printer
import com.tellex.pos.data.db.PrinterType
import com.tellex.pos.data.db.TableArea
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.core.Perm
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

data class ImportRow(val line: Int, val item: MenuItem?, val categoryName: String, val error: String?)

@Singleton
class MasterRepository @Inject constructor(
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
) {
    private val m get() = db.masters()

    val kitchens: Flow<List<Kitchen>> = m.kitchens()
    val printers: Flow<List<Printer>> = m.printers()
    val categories: Flow<List<Category>> = m.categories()
    val activeCategories: Flow<List<Category>> = m.activeCategories()
    val items: Flow<List<MenuItem>> = m.items()
    val activeItems: Flow<List<MenuItem>> = m.activeItems()
    val areas: Flow<List<TableArea>> = m.areas()
    val tables: Flow<List<DiningTable>> = m.tables()
    val deliveryPersons: Flow<List<DeliveryPerson>> = m.deliveryPersons()

    suspend fun item(id: Long) = m.item(id)
    suspend fun nextItemCode(): String = (m.maxNumericCode() + 1).toString()

    /**
     * Stable ids (shared with the cloud) never change: when an existing row is saved from a freshly built object,
     * the stored id is kept.
     */
    private suspend fun keep(id: Long, given: String, stored: suspend (Long) -> String?): String =
        if (id == 0L) given else stored(id)?.takeIf { it.isNotEmpty() } ?: given

    // ---------------- Sizes (variants) and add-ons ----------------

    val variants = db.options().variantsFlow()
    val addonGroups = db.options().groupsFlow()
    val addons = db.options().addonsFlow()
    val itemGroupLinks = db.options().linksFlow()

    private fun price(v: Long?) = v == null || (v > 0 && v <= Money.MAX_PAISE)

    suspend fun saveVariant(v: ItemVariant) {
        val name = Validators.cleanName(v.name, 30)
        if (name.isEmpty()) throw PosError(L("Enter the size name (e.g. Half, Full).", "साइज़ का नाम लिखें (जैसे हाफ़, फ़ुल)।"))
        if (v.priceDineIn <= 0 || !price(v.priceDineIn) || !price(v.priceTakeaway) || !price(v.priceDelivery) || !price(v.priceSwiggy) || !price(v.priceZomato))
            throw PosError(L("Enter a valid price for this size.", "इस साइज़ की सही कीमत लिखें।"))
        if (m.item(v.menuItemId) == null) throw PosError(L("Item not found.", "आइटम नहीं मिला।"))
        val dup = db.options().variants(v.menuItemId).firstOrNull { it.id != v.id && it.name.equals(name, true) }
        if (dup != null) throw PosError(L("This item already has a size called $name.", "इस आइटम में $name साइज़ पहले से है।"))
        guarded("VARIANT_SAVE", "item_variant") {
            val id = db.options().upsertVariant(v.copy(name = name, nameHi = v.nameHi.trim().take(30), uuid = keep(v.id, v.uuid) { db.options().variant(it)?.uuid }))
            (if (v.id == 0L) id else v.id) to "item=${v.menuItemId} $name ${Money.plain(v.priceDineIn)} active=${v.active}"
        }
    }

    suspend fun saveAddonGroup(g: AddonGroup): Long {
        val name = Validators.cleanName(g.name, 40)
        if (name.isEmpty()) throw PosError(L("Enter the group name (e.g. Extra toppings).", "ग्रुप का नाम लिखें (जैसे एक्स्ट्रा टॉपिंग)।"))
        if (g.minSelect !in 0..20 || g.maxSelect !in 0..20 || (g.maxSelect > 0 && g.minSelect > g.maxSelect))
            throw PosError(L("Minimum must be 0–20 and not more than the maximum (0 = no limit).", "न्यूनतम 0–20 हो और अधिकतम से ज़्यादा न हो (0 = कोई सीमा नहीं)।"))
        var saved = g.id
        guarded("ADDON_GROUP_SAVE", "addon_group") {
            val id = db.options().upsertGroup(g.copy(name = name, nameHi = g.nameHi.trim().take(40), uuid = keep(g.id, g.uuid) { db.options().group(it)?.uuid }))
            saved = if (g.id == 0L) id else g.id
            saved to "$name min=${g.minSelect} max=${g.maxSelect} active=${g.active}"
        }
        return saved
    }

    suspend fun saveAddon(a: Addon) {
        val name = Validators.cleanName(a.name, 40)
        if (name.isEmpty()) throw PosError(L("Enter the add-on name.", "ऐड-ऑन का नाम लिखें।"))
        if (a.price < 0 || a.price > Money.MAX_PAISE) throw PosError(L("Enter a valid price (0 for free).", "सही कीमत लिखें (मुफ़्त के लिए 0)।"))
        if (db.options().group(a.groupId) == null) throw PosError(L("Group not found.", "ग्रुप नहीं मिला।"))
        guarded("ADDON_SAVE", "addon") {
            val id = db.options().upsertAddon(a.copy(name = name, nameHi = a.nameHi.trim().take(40), uuid = keep(a.id, a.uuid) { db.options().addonsByIds(listOf(it)).firstOrNull()?.uuid }))
            (if (a.id == 0L) id else a.id) to "group=${a.groupId} $name ${Money.plain(a.price)} active=${a.active}"
        }
    }

    /** Which add-on groups are offered with an item, in order. */
    suspend fun setItemGroups(itemId: Long, groupIds: List<Long>) {
        if (m.item(itemId) == null) throw PosError(L("Item not found.", "आइटम नहीं मिला।"))
        guarded("ITEM_ADDON_GROUPS", "menu_item") {
            db.options().clearLinks(itemId)
            db.options().insertLinks(groupIds.distinct().mapIndexed { i, g -> ItemAddonGroup(itemId, g, i) })
            itemId to "groups=${groupIds.joinToString(",")}"
        }
    }

    private suspend fun guarded(action: String, entity: String, block: suspend () -> Pair<Any, String>) {
        val (actor, _) = auth.authorize(Perm.MANAGE_MASTERS, null)
        db.withTransaction {
            val (id, details) = block()
            audit.log(actor, action, entity, id, details)
        }
    }

    suspend fun saveKitchen(k: Kitchen) {
        val name = Validators.cleanName(k.name, 30)
        if (name.isEmpty()) throw PosError(L("Enter kitchen name.", "किचन का नाम लिखें।"))
        guarded("KITCHEN_SAVE", "kitchen") { val id = m.upsertKitchen(k.copy(name = name, uuid = keep(k.id, k.uuid) { m.kitchen(it)?.uuid })); (if (k.id == 0L) id else k.id) to name }
    }

    suspend fun savePrinter(p: Printer) {
        val name = Validators.cleanName(p.name, 30)
        if (name.isEmpty()) throw PosError(L("Enter printer name.", "प्रिंटर का नाम लिखें।"))
        if (p.type == PrinterType.NETWORK && !Validators.isValidIpv4(p.address)) throw PosError(L("Enter a valid IP address like 192.168.1.100", "सही IP पता लिखें, जैसे 192.168.1.100"))
        if (p.type == PrinterType.BLUETOOTH && !Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$").matches(p.address.uppercase())) throw PosError(L("Choose a paired Bluetooth printer.", "पेयर किया हुआ ब्लूटूथ प्रिंटर चुनें।"))
        if (p.port !in 1..65535) throw PosError(L("Port must be 1–65535.", "पोर्ट 1–65535 हो।"))
        guarded("PRINTER_SAVE", "printer") {
            val raw = m.upsertPrinter(p.copy(name = name, address = p.address.trim().uppercase(), uuid = keep(p.id, p.uuid) { m.printer(it)?.uuid }))
            val id = if (p.id == 0L) raw else p.id
            if (p.isBillPrinter) m.clearBillPrinterExcept(id)
            id to "$name ${p.type} ${p.address}"
        }
    }

    suspend fun saveCategory(c: Category) {
        val name = Validators.cleanName(c.name, 40)
        if (name.isEmpty()) throw PosError(L("Enter category name.", "कैटेगरी का नाम लिखें।"))
        val dup = m.categoryByName(name)
        if (dup != null && dup.id != c.id) throw PosError(L("A category with this name already exists.", "इस नाम की कैटेगरी पहले से है।"))
        guarded("CATEGORY_SAVE", "category") { val id = m.upsertCategory(c.copy(name = name, nameHi = c.nameHi.trim().take(40), uuid = keep(c.id, c.uuid) { m.category(it)?.uuid })); (if (c.id == 0L) id else c.id) to name }
    }

    fun validateItem(i: MenuItem): String? {
        if (i.code.isBlank() || !Regex("^[A-Za-z0-9-]{1,10}$").matches(i.code.trim())) return "Code must be 1-10 letters/numbers"
        if (Validators.cleanName(i.name, 60).isEmpty()) return "Name missing"
        if (i.priceDineIn <= 0 || i.priceDineIn > Money.MAX_PAISE) return "Price missing or invalid"
        if (listOfNotNull(i.priceTakeaway, i.priceDelivery, i.priceSwiggy, i.priceZomato).any { it <= 0 || it > Money.MAX_PAISE }) return "Invalid mode price"
        if (i.taxBps != null && i.taxBps !in 0..2800) return "GST must be 0-28%"
        return null
    }

    suspend fun saveItem(i: MenuItem) {
        val clean = i.copy(code = i.code.trim().uppercase(), name = Validators.cleanName(i.name, 60), nameHi = i.nameHi.trim().take(60), updatedAt = System.currentTimeMillis())
        validateItem(clean)?.let { throw PosError(L(it, itemErrorHi(it))) }
        if (m.category(clean.categoryId) == null) throw PosError(L("Choose a category.", "कैटेगरी चुनें।"))
        val dup = m.itemByCode(clean.code)
        if (dup != null && dup.id != clean.id) throw PosError(L("Item code ${clean.code} is already used by ${dup.name}.", "आइटम कोड ${clean.code} पहले से ${dup.name} में है।"))
        guarded("ITEM_SAVE", "menu_item") {
            if (clean.id == 0L) { val id = m.insertItem(clean); id to "${clean.code} ${clean.name} ${Money.plain(clean.priceDineIn)}" }
            else {
                val old = m.item(clean.id) ?: throw PosError(L("Item not found.", "आइटम नहीं मिला।"))
                // stock is only changed through stock entries, never by editing the item
                m.updateItem(clean.copy(stockQty = old.stockQty, uuid = old.uuid))
                clean.id to "${old.name}:${Money.plain(old.priceDineIn)} -> ${clean.name}:${Money.plain(clean.priceDineIn)} active=${clean.active}"
            }
        }
    }

    private fun itemErrorHi(en: String) = when {
        en.startsWith("Code") -> "कोड 1-10 अक्षर/अंक का हो"
        en.startsWith("Name") -> "नाम नहीं लिखा"
        en.startsWith("Price") -> "कीमत नहीं लिखी या गलत है"
        en.startsWith("Invalid mode") -> "मोड की कीमत गलत है"
        else -> "GST 0-28% हो"
    }

    suspend fun saveArea(a: TableArea) {
        val name = Validators.cleanName(a.name, 30)
        if (name.isEmpty()) throw PosError(L("Enter area name.", "एरिया का नाम लिखें।"))
        guarded("AREA_SAVE", "area") { val id = m.upsertArea(a.copy(name = name, uuid = keep(a.id, a.uuid) { m.area(it)?.uuid })); (if (a.id == 0L) id else a.id) to name }
    }

    suspend fun saveTable(t: DiningTable) {
        val name = Validators.cleanName(t.name, 12)
        if (name.isEmpty()) throw PosError(L("Enter table name.", "टेबल का नाम लिखें।"))
        if (!t.active && t.id != 0L && db.orders().activeForTable(t.id) != null) throw PosError(L("This table has a running order. Close it first.", "इस टेबल पर ऑर्डर चल रहा है। पहले उसे बंद करें।"))
        guarded("TABLE_SAVE", "table") { val id = m.upsertTable(t.copy(name = name, capacity = t.capacity.coerceIn(1, 50), uuid = keep(t.id, t.uuid) { m.table(it)?.uuid })); (if (t.id == 0L) id else t.id) to name }
    }

    /** Quickly add N tables named prefix1..prefixN in an area. */
    suspend fun addTables(areaId: Long, prefix: String, from: Int, count: Int) {
        if (count !in 1..100) throw PosError(L("Add between 1 and 100 tables.", "1 से 100 टेबल जोड़ें।"))
        guarded("TABLES_BULK_ADD", "area") {
            for (n in from until from + count) m.upsertTable(DiningTable(areaId = areaId, name = "${prefix.trim()}$n".take(12), sortOrder = n))
            areaId to "$prefix$from..${from + count - 1}"
        }
    }

    suspend fun saveDeliveryPerson(d: DeliveryPerson) {
        val name = Validators.cleanName(d.name, 40)
        if (name.isEmpty()) throw PosError(L("Enter name.", "नाम लिखें।"))
        if (d.phone.isNotBlank() && !Validators.isValidIndianMobile(d.phone)) throw PosError(L("Enter a valid 10-digit mobile number.", "सही 10 अंकों का मोबाइल नंबर लिखें।"))
        guarded("DELIVERY_PERSON_SAVE", "delivery_person") { val id = m.upsertDeliveryPerson(d.copy(name = name, uuid = keep(d.id, d.uuid) { m.deliveryPerson(it)?.uuid })); (if (d.id == 0L) id else d.id) to name }
    }

    // ---------- Bulk import (CSV) ----------

    companion object {
        const val CSV_HEADER = "code,name,hindi_name,category,veg(Y/N),price,takeaway_price,delivery_price,swiggy_price,zomato_price,gst_percent,track_stock(Y/N)"

        fun splitCsv(line: String): List<String> {
            val out = ArrayList<String>(); val sb = StringBuilder(); var q = false; var i = 0
            while (i < line.length) {
                val ch = line[i]
                when {
                    ch == '"' && q && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
                    ch == '"' -> q = !q
                    ch == ',' && !q -> { out += sb.toString().trim(); sb.clear() }
                    else -> sb.append(ch)
                }
                i++
            }
            out += sb.toString().trim()
            return out
        }
    }

    /** Parses CSV text and validates every row. Nothing is saved here. */
    suspend fun parseItemsCsv(text: String): List<ImportRow> {
        val lines = text.replace("﻿", "").lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return emptyList()
        val start = if (lines[0].lowercase().startsWith("code")) 1 else 0
        val seen = HashSet<String>()
        return lines.drop(start).mapIndexed { idx, raw ->
            val n = idx + start + 1
            val c = splitCsv(raw)
            fun col(i: Int) = c.getOrNull(i)?.trim().orEmpty()
            fun price(i: Int): Long? = col(i).takeIf { it.isNotEmpty() }?.let { Money.parse(it) ?: -1 }
            val code = col(0).uppercase(); val cat = Validators.cleanName(col(3), 40)
            val err = when {
                c.size < 6 -> "Too few columns"
                cat.isEmpty() -> "Category missing"
                !seen.add(code) -> "Duplicate code in file"
                listOf(5, 6, 7, 8, 9).any { price(it) == -1L } -> "Invalid price"
                col(10).isNotEmpty() && com.tellex.pos.core.Bps.parse(col(10)) == null -> "Invalid GST %"
                else -> null
            }
            if (err != null) return@mapIndexed ImportRow(n, null, cat, err)
            val item = MenuItem(
                code = code, name = Validators.cleanName(col(1), 60), nameHi = col(2).take(60), categoryId = 0,
                isVeg = !col(4).equals("N", true), priceDineIn = price(5) ?: 0, priceTakeaway = price(6), priceDelivery = price(7),
                priceSwiggy = price(8), priceZomato = price(9), taxBps = col(10).takeIf { it.isNotEmpty() }?.let { com.tellex.pos.core.Bps.parse(it) },
                trackStock = col(11).equals("Y", true),
            )
            val v = validateItem(item) ?: m.itemByCode(code)?.let { "Code already exists (${it.name})" }
            ImportRow(n, if (v == null) item else null, cat, v)
        }
    }

    /** Imports all rows atomically; refuses if any row has an error. Creates missing categories. */
    suspend fun importItems(rows: List<ImportRow>): Int {
        if (rows.isEmpty() || rows.any { it.error != null }) throw PosError(L("Fix the errors in the file first.", "पहले फ़ाइल की गलतियाँ ठीक करें।"))
        var count = 0
        guarded("ITEMS_BULK_IMPORT", "menu_item") {
            val catIds = HashMap<String, Long>()
            for (r in rows) {
                val key = r.categoryName.lowercase()
                val cid = catIds[key] ?: (m.categoryByName(r.categoryName)?.id ?: m.upsertCategory(Category(name = r.categoryName))).also { catIds[key] = it }
                m.insertItem(r.item!!.copy(categoryId = cid, updatedAt = System.currentTimeMillis()))
                count++
            }
            "bulk" to "$count items"
        }
        return count
    }

    // ---------- Sample data for first-run ----------

    suspend fun seedSample(withMenu: Boolean, tableCount: Int) {
        db.withTransaction {
            val kMain = m.upsertKitchen(Kitchen(name = "Main Kitchen", sortOrder = 1))
            val area = m.upsertArea(TableArea(name = "Main Hall", sortOrder = 1))
            for (n in 1..tableCount.coerceIn(0, 100)) m.upsertTable(DiningTable(areaId = area, name = "T$n", sortOrder = n))
            if (!withMenu) return@withTransaction
            val kTandoor = m.upsertKitchen(Kitchen(name = "Tandoor", sortOrder = 2))
            val kBar = m.upsertKitchen(Kitchen(name = "Beverages", sortOrder = 3))
            data class S(val cat: String, val hi: String, val k: Long, val items: List<Triple<String, String, Pair<Int, Boolean>>>)
            val sample = listOf(
                S("Starters", "स्टार्टर", kTandoor, listOf(Triple("Paneer Tikka", "पनीर टिक्का", 240 to true), Triple("Chicken Tikka", "चिकन टिक्का", 280 to false), Triple("Veg Spring Roll", "वेज स्प्रिंग रोल", 160 to true), Triple("Chicken 65", "चिकन 65", 260 to false))),
                S("Main Course", "मेन कोर्स", kMain, listOf(Triple("Dal Makhani", "दाल मखनी", 220 to true), Triple("Paneer Butter Masala", "पनीर बटर मसाला", 260 to true), Triple("Butter Chicken", "बटर चिकन", 320 to false), Triple("Kadai Veg", "कड़ाही वेज", 220 to true), Triple("Dal Tadka", "दाल तड़का", 180 to true))),
                S("Breads", "रोटी", kTandoor, listOf(Triple("Tandoori Roti", "तंदूरी रोटी", 25 to true), Triple("Butter Naan", "बटर नान", 50 to true), Triple("Garlic Naan", "गार्लिक नान", 70 to true), Triple("Lachha Paratha", "लच्छा पराठा", 60 to true))),
                S("Rice", "चावल", kMain, listOf(Triple("Jeera Rice", "जीरा राइस", 150 to true), Triple("Veg Biryani", "वेज बिरयानी", 220 to true), Triple("Chicken Biryani", "चिकन बिरयानी", 280 to false))),
                S("Beverages", "पेय", kBar, listOf(Triple("Masala Chai", "मसाला चाय", 30 to true), Triple("Sweet Lassi", "मीठी लस्सी", 80 to true), Triple("Fresh Lime Soda", "फ्रेश लाइम सोडा", 70 to true), Triple("Mineral Water", "पानी की बोतल", 20 to true))),
                S("Desserts", "मिठाई", kMain, listOf(Triple("Gulab Jamun (2 pc)", "गुलाब जामुन", 70 to true), Triple("Ice Cream", "आइसक्रीम", 90 to true))),
            )
            var code = 1
            sample.forEachIndexed { ci, s ->
                val cid = m.upsertCategory(Category(name = s.cat, nameHi = s.hi, kitchenId = s.k, sortOrder = ci + 1))
                s.items.forEachIndexed { ii, (name, hi, pv) ->
                    m.insertItem(MenuItem(code = (code++).toString(), name = name, nameHi = hi, categoryId = cid, kitchenId = s.k, isVeg = pv.second, priceDineIn = pv.first * 100L, sortOrder = ii, updatedAt = System.currentTimeMillis()))
                }
            }
        }
    }
}
