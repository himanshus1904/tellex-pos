package com.tellex.pos.sync.server

import androidx.room.InvalidationTracker
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.di.AppScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Turns database changes into small "something changed" topics for connected screens (they then re-fetch).
 * Works for every change, from any device, with no extra code in the business logic. Bursts are merged
 * (one push at most every 250 ms).
 */
@Singleton
class LiveHub @Inject constructor(private val db: AppDatabase, @AppScope private val scope: CoroutineScope) {
    private val topicsByTable = mapOf(
        "orders" to setOf(FLOOR, KITCHEN), "order_items" to setOf(FLOOR, KITCHEN), "kots" to setOf(FLOOR, KITCHEN),
        "bills" to setOf(FLOOR, BILLS), "payments" to setOf(BILLS), "work_periods" to setOf(FLOOR, KITCHEN, STATUS),
        "dining_tables" to setOf(FLOOR), "table_areas" to setOf(FLOOR), "kitchens" to setOf(KITCHEN, MENU),
        "menu_items" to setOf(MENU), "categories" to setOf(MENU), "license_state" to setOf(STATUS), "users" to setOf(STAFF),
        "online_orders" to setOf(ONLINE, FLOOR),
    )
    private val _events = MutableSharedFlow<Set<String>>(extraBufferCapacity = 64)
    val events: SharedFlow<Set<String>> = _events
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val scheduled = AtomicBoolean(false)
    private val started = AtomicBoolean(false)

    private val observer = object : InvalidationTracker.Observer(topicsByTable.keys.toTypedArray()) {
        override fun onInvalidated(tables: Set<String>) {
            tables.forEach { t -> topicsByTable[t]?.let { pending.addAll(it) } }
            if (scheduled.compareAndSet(false, true)) scope.launch {
                delay(250)
                scheduled.set(false)
                val out = pending.toSet(); pending.removeAll(out)
                if (out.isNotEmpty()) _events.emit(out)
            }
        }
    }

    fun start() { if (started.compareAndSet(false, true)) db.invalidationTracker.addObserver(observer) }
    fun stop() { if (started.compareAndSet(true, false)) db.invalidationTracker.removeObserver(observer) }

    companion object {
        const val FLOOR = "floor"; const val KITCHEN = "kitchen"; const val BILLS = "bills"; const val MENU = "menu"; const val ONLINE = "online"
        const val STATUS = "status"; const val STAFF = "staff"
    }
}
