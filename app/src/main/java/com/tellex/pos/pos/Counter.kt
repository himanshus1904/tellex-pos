@file:UseSerializers(UuidText::class)

package com.tellex.pos.pos

import android.content.Context
import com.tellex.pos.cloudproto.Floor
import com.tellex.pos.cloudproto.FloorTable
import com.tellex.pos.cloudproto.LineIn
import com.tellex.pos.cloudproto.OrderDto
import com.tellex.pos.cloudproto.SellMenu
import com.tellex.pos.cloudproto.UuidText
import com.tellex.pos.data.SecretBox
import com.tellex.pos.device.DeviceStore
import com.tellex.pos.net.Cloud
import com.tellex.pos.net.NetworkException
import com.tellex.pos.net.wireJson
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** One line being added to an order (not yet sent). Prices shown are the device's; the cloud prices again when it saves. */
@Serializable
data class CartLine(
    val key: String, val itemId: UUID, val variantId: UUID? = null, val addonIds: List<UUID> = emptyList(), val qty: Int, val note: String = "",
    val name: String, val nameHi: String = "", val variantName: String = "", val addonsText: String = "", val unitPrice: Long, val isVeg: Boolean = true,
) {
    fun toLineIn() = LineIn(itemId, qty, note, variantId, addonIds)
    val lineTotal: Long get() = unitPrice * qty
    val title: String get() = if (variantName.isBlank()) name else "$name ($variantName)"
}

/** What the order screen hands to the bill screen when billing lines that are not saved in the cloud yet. */
class PendingBill(val type: String, val tableId: UUID?, val order: OrderDto?, val cart: List<CartLine>, val requestId: String, val draftKey: String, val tried: Boolean)

/**
 * The counter's view of the restaurant, from the cloud when it can be reached and from its own copy when not, so the
 * screens do not need to know which. [offline] is true when the cloud cannot be used right now (no internet, or the
 * cashier signed in without it).
 */
@Singleton
class Counter @Inject constructor(
    private val api: PosApi,
    private val cloud: Cloud,
    private val store: CounterStore,
    private val session: StaffSession,
    private val device: DeviceStore,
) {
    @Volatile var pending: PendingBill? = null

    val offline: Boolean get() = !cloud.online.value || session.current?.offline == true
    private val isCounter get() = device.current?.isCounter == true

    /** The menu to sell from: a counter uses its copy (kept current by [CounterSync]); a waiter phone asks the cloud. */
    suspend fun menu(): SellMenu {
        if (isCounter) store.pack.value?.menu?.let { return it }
        return api.menu()
    }

    suspend fun floor(): Floor {
        if (!offline || !isCounter) {
            try { return api.floor() } catch (e: NetworkException) { if (!isCounter) throw e }
        }
        return offlineFloor() ?: throw NetworkException()
    }

    /** Tables and running orders from the counter's copy, minus what this counter already billed offline. */
    fun offlineFloor(): Floor? {
        val pack = store.pack.value ?: return null
        val billed = store.queue.value.mapNotNull { it.bill.orderId }.toSet()
        val running = store.running.value.filter { it.order.status == "OPEN" && it.order.id !in billed }
        val byTable = running.filter { it.order.tableId != null }.associateBy { it.order.tableId }
        return Floor(
            serverTime = System.currentTimeMillis(), dayOpen = pack.day != null && pack.day.closedAt == null, areas = pack.areas,
            tables = pack.tables.map { t -> FloorTable(t.id, t.name, t.areaId, 0, byTable[t.id]?.order) },
            others = running.filter { it.order.tableId == null }.map { it.order },
        )
    }

    suspend fun order(id: UUID): OrderDto {
        if (!offline) {
            try { return api.order(id) } catch (e: NetworkException) { if (!isCounter) throw e }
        }
        return store.running.value.firstOrNull { it.order.id == id }
            ?: throw NetworkException()
    }

    /** The cached running order on [tableId], if any (offline). */
    fun cachedOrderOnTable(tableId: UUID): OrderDto? {
        val billed = store.queue.value.mapNotNull { it.bill.orderId }.toSet()
        return store.running.value.firstOrNull { it.order.tableId == tableId && it.order.status == "OPEN" && it.order.id !in billed }
    }
}

/**
 * Lines not yet sent, kept sealed on the device per table / order so a closed app or a dead battery does not lose an
 * order being taken. The [requestId] is kept with them: sending again after an unclear failure can never make a second KOT.
 */
@Singleton
class DraftStore @Inject constructor(@ApplicationContext ctx: Context) {
    /** [tried] = a send with [requestId] was made and its answer lost. */
    @Serializable class Draft(val lines: List<CartLine>, val requestId: String, val at: Long, val tried: Boolean = false)
    private val prefs = ctx.getSharedPreferences("tellex_drafts", Context.MODE_PRIVATE)
    private val ser = Draft.serializer()

    fun load(key: String): Draft? = runCatching {
        val d = wireJson.decodeFromString(ser, SecretBox.open(prefs.getString(key, null) ?: return null))
        if (System.currentTimeMillis() - d.at > 24 * 3_600_000L) { clear(key); null } else d
    }.getOrNull()

    fun save(key: String, lines: List<CartLine>, requestId: String, tried: Boolean) {
        if (lines.isEmpty()) { clear(key); return }
        prefs.edit().putString(key, SecretBox.seal(wireJson.encodeToString(ser, Draft(lines, requestId, System.currentTimeMillis(), tried)))).apply()
    }

    fun clear(key: String) { prefs.edit().remove(key).apply() }
}
