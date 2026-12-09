package com.tellex.pos.cloudproto

import com.tellex.pos.core.AddonPickDto
import com.tellex.pos.core.L
import com.tellex.pos.core.PosError
import java.util.UUID

/**
 * Prices an item with its size and add-ons from a [SellMenu], with the same rules and messages as the cloud's
 * `price()` (cloud/pos/Menu.kt). Counters use it to show prices and to bill offline; online, the cloud prices again and
 * its answer is the one saved. MenuPricerTest keeps the two in step.
 */
class MenuPricer(val menu: SellMenu) {
    class Priced(val unitPrice: Long, val variant: SellVariantDto?, val addons: List<AddonPickDto>)

    private val items = menu.items.associateBy { it.id }
    private val sizes = menu.variants.groupBy { it.itemId }
    private val groups = menu.addonGroups.associateBy { it.id }
    private val addons = menu.addons.associateBy { it.id }
    private val addonOrder = menu.addons.withIndex().associate { it.value.id to it.index }

    fun item(id: UUID): SellItemDto? = items[id]
    fun sizesOf(itemId: UUID): List<SellVariantDto> = sizes[itemId].orEmpty()
    fun groupsOf(item: SellItemDto): List<SellAddonGroup> = item.addonGroupIds.mapNotNull { groups[it] }
    fun addonsOf(groupId: UUID): List<SellAddon> = menu.addons.filter { it.groupId == groupId }
    /** True when the item needs choices (a size, or add-ons to pick) before it can be added. */
    fun needsChoice(item: SellItemDto) = sizesOf(item.id).isNotEmpty() || groupsOf(item).isNotEmpty()

    private fun rule(en: String, hi: String): Nothing = throw PosError(L(en, hi))

    fun price(type: String, itemId: UUID, variantId: UUID?, addonIds: List<UUID>): Priced {
        val item = items[itemId] ?: rule("An item is no longer available. Refresh the menu.", "एक आइटम अब उपलब्ध नहीं है। मेनू रीफ़्रेश करें।")
        if (!item.available) rule("${item.name} is out of stock.", "${item.name} स्टॉक में नहीं है।")
        val itemSizes = sizesOf(item.id)
        val variant = when {
            itemSizes.isEmpty() -> { if (variantId != null) rule("${item.name} has no sizes. Refresh the menu.", "${item.name} के साइज़ नहीं हैं। मेनू रीफ़्रेश करें।"); null }
            variantId == null -> rule("Choose a size for ${item.name}.", "${item.name} का साइज़ चुनें।")
            else -> itemSizes.firstOrNull { it.id == variantId && it.available }
                ?: rule("That size of ${item.name} is no longer available.", "${item.name} का यह साइज़ अब उपलब्ध नहीं।")
        }
        if (addonIds.size != addonIds.toSet().size || addonIds.size > 30) rule("Check the add-ons.", "ऐड-ऑन जाँचें।")
        val itemGroups = groupsOf(item)
        val chosen = addonIds.map { id ->
            addons[id]?.takeIf { a -> itemGroups.any { it.id == a.groupId } }
                ?: rule("An add-on is not available for ${item.name}. Refresh the menu.", "${item.name} के लिए एक ऐड-ऑन उपलब्ध नहीं। मेनू रीफ़्रेश करें।")
        }
        itemGroups.forEach { g ->
            val n = chosen.count { it.groupId == g.id }
            if (n < g.minSelect) rule("${item.name}: choose at least ${g.minSelect} from ${g.name}.", "${item.name}: ${g.name} में से कम से कम ${g.minSelect} चुनें।")
            if (g.maxSelect > 0 && n > g.maxSelect) rule("${item.name}: choose at most ${g.maxSelect} from ${g.name}.", "${item.name}: ${g.name} में से ज़्यादा से ज़्यादा ${g.maxSelect} चुनें।")
        }
        val picks = itemGroups.flatMap { g -> chosen.filter { it.groupId == g.id }.sortedBy { addonOrder[it.id] } }
            .map { AddonPickDto(it.id.toString(), it.name, it.price, it.nameHi) }
        val base = (variant?.prices ?: item.prices).toPriceSet().forType(type)
        return Priced(base + picks.sumOf { it.price }, variant, picks)
    }
}
