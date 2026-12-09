@file:UseSerializers(com.tellex.cloud.UuidSerializer::class, com.tellex.cloud.InstantMillisSerializer::class)

package com.tellex.cloud.pos

import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

import com.tellex.cloud.Tx
import com.tellex.cloud.uuid
import com.tellex.pos.core.AddonPickDto
import com.tellex.pos.core.PriceSet
import java.sql.ResultSet
import java.util.UUID

/** A menu item as one outlet sells it: the shared menu with that outlet's overrides applied. */
data class SellItem(
    val id: UUID, val code: String, val name: String, val nameHi: String, val isVeg: Boolean,
    /** Outlet override, else the item's rate, else null (the outlet's default rate applies). */
    val taxBps: Int?,
    /** Outlet override, else the item's section, else its category's section. */
    val kitchenId: UUID?,
    val prices: PriceSet, val trackStock: Boolean,
    /** Switched on in the menu, its category is on, and this outlet sells it. */
    val listed: Boolean,
    /** Not marked out of stock at this outlet. */
    val available: Boolean,
)

data class SellVariant(val id: UUID, val itemId: UUID, val name: String, val nameHi: String, val prices: PriceSet, val sellable: Boolean)

/** One line as priced by the outlet (never by the client). [unitPrice] includes the size and the add-ons. */
data class Priced(val unitPrice: Long, val variant: SellVariant?, val addons: List<AddonPickDto>)

private fun ResultSet.prices(prefix: String = "") = PriceSet(
    getLong("${prefix}p_dine"),
    getObject("${prefix}p_take")?.let { getLong("${prefix}p_take") }, getObject("${prefix}p_del")?.let { getLong("${prefix}p_del") },
    getObject("${prefix}p_swg")?.let { getLong("${prefix}p_swg") }, getObject("${prefix}p_zom")?.let { getLong("${prefix}p_zom") },
)

/** Items of [business] by id, as [outlet] sells them. Items of another business are simply not found. */
internal fun Tx.sellItems(outlet: UUID, business: UUID, ids: Collection<UUID>): Map<UUID, SellItem> {
    if (ids.isEmpty()) return emptyMap()
    return query("""
        SELECT i.id, i.code, i.name, i.name_hi, i.is_veg, i.track_stock,
               COALESCE(s.tax_bps, i.tax_bps) AS tax_bps, COALESCE(s.kitchen_id, i.kitchen_id, c.kitchen_id) AS kitchen_id,
               COALESCE(s.price_dine_in, i.price_dine_in) AS p_dine, COALESCE(s.price_takeaway, i.price_takeaway) AS p_take,
               COALESCE(s.price_delivery, i.price_delivery) AS p_del, COALESCE(s.price_swiggy, i.price_swiggy) AS p_swg,
               COALESCE(s.price_zomato, i.price_zomato) AS p_zom,
               i.active AND c.active AND NOT COALESCE(s.hidden, false) AS listed, COALESCE(s.available, true) AS available
        FROM menu_items i JOIN menu_categories c ON c.id = i.category_id
        LEFT JOIN outlet_item_settings s ON s.item_id = i.id AND s.outlet_id = ?
        WHERE i.business_id = ? AND i.id = ANY(?)""", outlet, business, uuids(ids)) {
        SellItem(it.uuid("id")!!, it.getString("code"), it.getString("name"), it.getString("name_hi"), it.getBoolean("is_veg"),
            it.getObject("tax_bps")?.let { _ -> it.getInt("tax_bps") }, it.uuid("kitchen_id"), it.prices(), it.getBoolean("track_stock"),
            it.getBoolean("listed"), it.getBoolean("available"))
    }.associateBy { it.id }
}

/** Item of [business] by its code (online orders are matched to the menu this way). */
internal fun Tx.sellItemByCode(outlet: UUID, business: UUID, code: String): SellItem? {
    val id = one("SELECT id FROM menu_items WHERE business_id = ? AND lower(code) = lower(?)", business, code.trim()) { it.uuid("id")!! } ?: return null
    return sellItems(outlet, business, listOf(id))[id]
}

/** Active sizes of the items, with the outlet's prices; a size the outlet marked unavailable is not sellable. */
internal fun Tx.variants(outlet: UUID, itemIds: Collection<UUID>): Map<UUID, List<SellVariant>> =
    query("""
        SELECT v.id, v.item_id, v.name, v.name_hi,
               COALESCE(o.price_dine_in, v.price_dine_in) AS p_dine, COALESCE(o.price_takeaway, v.price_takeaway) AS p_take,
               COALESCE(o.price_delivery, v.price_delivery) AS p_del, COALESCE(o.price_swiggy, v.price_swiggy) AS p_swg,
               COALESCE(o.price_zomato, v.price_zomato) AS p_zom, COALESCE(o.available, true) AS available
        FROM item_variants v LEFT JOIN outlet_variant_settings o ON o.variant_id = v.id AND o.outlet_id = ?
        WHERE v.item_id = ANY(?) AND v.active ORDER BY v.sort_order, v.id""", outlet, uuids(itemIds)) {
        SellVariant(it.uuid("id")!!, it.uuid("item_id")!!, it.getString("name"), it.getString("name_hi"), it.prices(), it.getBoolean("available"))
    }.groupBy { it.itemId }

private class Group(val id: UUID, val name: String, val min: Int, val max: Int)
private class AddonRow(val id: UUID, val groupId: UUID, val name: String, val nameHi: String, val price: Long, val active: Boolean)

/** What the customer chose for one item: its size and add-ons (ids from the menu). */
@Serializable data class Choice(val variantId: UUID? = null, val addonIds: List<UUID> = emptyList())

/**
 * Prices each (item, choice) for an order of [type], from the database only. Checks the size belongs to the item and
 * is sold here, and that every add-on group's minimum and maximum are respected. Same rules as the device.
 */
internal fun Tx.price(outlet: UUID, business: UUID, type: String, lines: List<Pair<SellItem, Choice>>): List<Priced> {
    if (lines.isEmpty()) return emptyList()
    val itemIds = lines.map { it.first.id }.toSet()
    val variants = variants(outlet, itemIds)
    val groupsByItem = query("""
        SELECT l.item_id, g.id, g.name, g.min_select, g.max_select FROM item_addon_groups l JOIN addon_groups g ON g.id = l.group_id
        WHERE l.item_id = ANY(?) AND g.active AND g.business_id = ? ORDER BY l.sort_order, g.id""", uuids(itemIds), business) {
        it.uuid("item_id")!! to Group(it.uuid("id")!!, it.getString("name"), it.getInt("min_select"), it.getInt("max_select"))
    }.groupBy({ it.first }, { it.second })
    val chosenIds = lines.flatMap { it.second.addonIds }.toSet()
    val addons = if (chosenIds.isEmpty()) emptyMap() else query(
        "SELECT id, group_id, name, name_hi, price, active FROM addons WHERE id = ANY(?) AND business_id = ? ORDER BY sort_order, id", uuids(chosenIds), business) {
        AddonRow(it.uuid("id")!!, it.uuid("group_id")!!, it.getString("name"), it.getString("name_hi"), it.getLong("price"), it.getBoolean("active"))
    }.associateBy { it.id }
    val addonOrder = addons.keys.withIndex().associate { it.value to it.index }   // sort_order, id

    return lines.map { (item, choice) ->
        val sizes = variants[item.id].orEmpty()
        val variant = when {
            sizes.isEmpty() -> { if (choice.variantId != null) rule("${item.name} has no sizes. Refresh the menu.", "${item.name} के साइज़ नहीं हैं। मेनू रीफ़्रेश करें।"); null }
            choice.variantId == null -> rule("Choose a size for ${item.name}.", "${item.name} का साइज़ चुनें।")
            else -> sizes.firstOrNull { it.id == choice.variantId && it.sellable }
                ?: rule("That size of ${item.name} is no longer available.", "${item.name} का यह साइज़ अब उपलब्ध नहीं।")
        }
        if (choice.addonIds.size != choice.addonIds.toSet().size || choice.addonIds.size > 30) rule("Check the add-ons.", "ऐड-ऑन जाँचें।")
        val groups = groupsByItem[item.id].orEmpty()
        val chosen = choice.addonIds.map { id -> addons[id]?.takeIf { a -> a.active && groups.any { it.id == a.groupId } }
            ?: rule("An add-on is not available for ${item.name}. Refresh the menu.", "${item.name} के लिए एक ऐड-ऑन उपलब्ध नहीं। मेनू रीफ़्रेश करें।") }
        groups.forEach { g ->
            val n = chosen.count { it.groupId == g.id }
            if (n < g.min) rule("${item.name}: choose at least ${g.min} from ${g.name}.", "${item.name}: ${g.name} में से कम से कम ${g.min} चुनें।")
            if (g.max > 0 && n > g.max) rule("${item.name}: choose at most ${g.max} from ${g.name}.", "${item.name}: ${g.name} में से ज़्यादा से ज़्यादा ${g.max} चुनें।")
        }
        val picks = groups.flatMap { g -> chosen.filter { it.groupId == g.id }.sortedBy { addonOrder[it.id] } }
            .map { AddonPickDto(it.id.toString(), it.name, it.price, it.nameHi) }
        Priced((variant?.prices ?: item.prices).forType(type) + picks.sumOf { it.price }, variant, picks)
    }
}
