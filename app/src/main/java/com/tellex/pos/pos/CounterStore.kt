package com.tellex.pos.pos

import android.content.Context
import android.util.Log
import com.tellex.pos.cloudproto.CounterPack
import com.tellex.pos.cloudproto.OfflineBillUp
import com.tellex.pos.cloudproto.OrderDto
import com.tellex.pos.data.SecretBox
import com.tellex.pos.net.wireJson
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** An offline bill waiting to be uploaded. FAILED ones are kept and shown until they go through or someone checks them. */
@Serializable
data class QueuedBill(val bill: OfflineBillUp, val status: String = PENDING, val message: String = "", val attempts: Int = 0, val outletId: String = "") {
    companion object { const val PENDING = "PENDING"; const val FAILED = "FAILED" }
}

/**
 * The highest offline bill number used per series and financial year ([key]), the outlet the offline copy belongs to,
 * what the device knows about time and the cloud, bills uploaded lately (so a retried bill is never saved twice), and
 * orders whose online bill or payment got no answer (they must not be billed offline until the cloud has answered).
 */
@Serializable
data class CounterState(
    val series: String = "", val lastNo: Map<String, Long> = emptyMap(), val lastContact: Long = 0, val clockSkew: Long = 0, val outletId: String = "",
    val uploadedIds: List<String> = emptyList(),
    /** order id → when an online bill / payment for it was sent without a clear answer. */
    val unconfirmed: Map<String, Long> = emptyMap(),
) {
    companion object { fun key(series: String, fy: String) = "$series|$fy" }
}

/** A bill made now, or the one already made with the same id (a retry). */
class Added(val bill: OfflineBillUp, val isNew: Boolean)

/**
 * What a counter keeps so it can bill without the internet: the cloud's [CounterPack], a copy of running orders, and
 * the offline bills not yet uploaded. Each piece is one file sealed with the device's hardware key and replaced
 * atomically, so a power cut leaves either the old or the new copy, never half of one. An offline bill is written
 * before its number is recorded as used, and on start the highest number is recomputed from the bill files' names, so
 * even a file that can no longer be opened keeps its number from being used again.
 */
@Singleton
class CounterStore @Inject constructor(@ApplicationContext ctx: Context) {
    private val dir = File(ctx.noBackupFilesDir, "counter").apply { mkdirs() }
    private val qdir = File(dir, "queue").apply { mkdirs() }
    private val damagedDir = File(dir, "damaged")
    private val lock = Mutex()

    private val _pack = MutableStateFlow<CounterPack?>(null)
    val pack: StateFlow<CounterPack?> = _pack.asStateFlow()
    private val _running = MutableStateFlow<List<OrderDto>>(emptyList())
    val running: StateFlow<List<OrderDto>> = _running.asStateFlow()
    private val _queue = MutableStateFlow<List<QueuedBill>>(emptyList())
    val queue: StateFlow<List<QueuedBill>> = _queue.asStateFlow()
    private val _state = MutableStateFlow(CounterState())
    val state: StateFlow<CounterState> = _state.asStateFlow()
    private val _damaged = MutableStateFlow(0)
    /** Saved bills that could not be opened (moved aside; shown so someone checks them). */
    val damaged: StateFlow<Int> = _damaged.asStateFlow()
    @Volatile private var loaded = false

    // only the error type is logged: a decoding message can quote the file's contents (PIN hashes)
    private fun <T> read(f: File, s: KSerializer<T>): T? = runCatching {
        if (!f.exists()) return null
        val text = SecretBox.open(f.readText())
        if (text.isEmpty()) null else wireJson.decodeFromString(s, text)
    }.onFailure { Log.w("Tellex", "counter store: cannot read ${f.name} (${it.javaClass.simpleName})") }.getOrNull()

    private fun <T> write(f: File, s: KSerializer<T>, v: T) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.outputStream().use { o -> o.write(SecretBox.seal(wireJson.encodeToString(s, v)).toByteArray()); o.fd.sync() }
        if (!tmp.renameTo(f)) error("Could not save ${f.name}")
    }

    private fun qfile(b: OfflineBillUp) = File(qdir, "%s-%s-%010d-%s.bin".format(b.series, b.fy, b.billNo, b.id))
    private val qname = Regex("^(.+)-([0-9]{4}-[0-9]{2})-([0-9]{10})-[0-9a-fA-F-]{36}\\.bin$")

    /** Loads everything once (on a background thread). Safe to call again. */
    suspend fun load() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (loaded) return@withLock
            _pack.value = read(File(dir, "pack.bin"), CounterPack.serializer())
            _running.value = read(File(dir, "running.bin"), ListSerializer(OrderDto.serializer())).orEmpty()
            var st = read(File(dir, "state.bin"), CounterState.serializer()) ?: CounterState()
            val q = ArrayList<QueuedBill>()
            qdir.listFiles { f -> f.name.endsWith(".bin") }.orEmpty().sortedBy { it.name }.forEach { f ->
                // the number in the name counts as used whether or not the file can be opened
                qname.matchEntire(f.name)?.let { m ->
                    val k = CounterState.key(m.groupValues[1], m.groupValues[2]); val no = m.groupValues[3].toLong()
                    if (no > (st.lastNo[k] ?: 0)) st = st.copy(lastNo = st.lastNo + (k to no))
                }
                val b = read(f, QueuedBill.serializer())
                if (b != null) q += b else { damagedDir.mkdirs(); f.renameTo(File(damagedDir, f.name)) }
            }
            _damaged.value = damagedDir.listFiles().orEmpty().size
            _queue.value = q
            _state.value = st
            loaded = true
        }
    }

    suspend fun savePack(p: CounterPack) = withContext(Dispatchers.IO) {
        lock.withLock {
            write(File(dir, "pack.bin"), CounterPack.serializer(), p)
            _pack.value = p
            if (_state.value.series != p.series) setState(_state.value.copy(series = p.series))
        }
    }

    /**
     * The cloud's running orders, fetched starting at [fetchedAt]. Orders this counter billed are left out, and orders
     * whose online bill went unanswered before the fetch are settled by it (the cloud's answer is now known).
     */
    suspend fun saveRunning(orders: List<OrderDto>, fetchedAt: Long) = withContext(Dispatchers.IO) {
        lock.withLock {
            val billedHere = _queue.value.mapNotNull { it.bill.orderId }.toSet()
            val list = orders.filter { it.order.id !in billedHere }
            write(File(dir, "running.bin"), ListSerializer(OrderDto.serializer()), list); _running.value = list
            val s = _state.value
            // an online bill call times out after 25 s: one sent over a minute before this fetch is reflected in it
            val keep = s.unconfirmed.filterValues { it > fetchedAt - 60_000 }
            if (keep.size != s.unconfirmed.size) setState(s.copy(unconfirmed = keep))
        }
    }

    private fun setState(s: CounterState) { write(File(dir, "state.bin"), CounterState.serializer(), s); _state.value = s }

    /** The cloud answered just now; [skew] = cloud clock minus ours. */
    suspend fun contact(now: Long, skew: Long) = withContext(Dispatchers.IO) {
        lock.withLock {
            val s = _state.value
            // write at most once a minute: this runs after every call
            if (now - s.lastContact > 60_000 || kotlin.math.abs(skew - s.clockSkew) > 30_000) setState(s.copy(lastContact = now, clockSkew = skew))
        }
    }

    /** An online bill / payment for [orderIds] is about to be sent; until the cloud confirms, they are not billed offline. */
    suspend fun markUnconfirmed(orderIds: Collection<UUID>) = withContext(Dispatchers.IO) {
        lock.withLock { val s = _state.value; val now = System.currentTimeMillis(); setState(s.copy(unconfirmed = s.unconfirmed + orderIds.associate { it.toString() to now })) }
    }

    /** The cloud answered (saved or refused) for [orderIds]. */
    suspend fun confirmed(orderIds: Collection<UUID>) = withContext(Dispatchers.IO) {
        lock.withLock { val s = _state.value; setState(s.copy(unconfirmed = s.unconfirmed - orderIds.map { it.toString() }.toSet())) }
    }

    /**
     * Gives the next offline bill number of [series] in [fy] to [make] and saves the bill it returns, together, so two
     * bills never share a number and a number is never lost. [packLastNo] is the cloud's highest saved number for [fy].
     * A bill with an [id] already saved (or uploaded lately) is returned as it is: a retry never makes a second bill.
     */
    suspend fun addBill(id: UUID, orderId: UUID?, series: String, fy: String, packLastNo: Long, make: (no: Long) -> OfflineBillUp): Added = withContext(Dispatchers.IO) {
        lock.withLock {
            _queue.value.firstOrNull { it.bill.id == id }?.let { return@withLock Added(it.bill, false) }
            val s = _state.value
            if (id.toString() in s.uploadedIds) throw com.tellex.pos.core.PosError(com.tellex.pos.core.L("This bill is already saved and sent.", "यह बिल पहले ही सेव होकर भेजा जा चुका है।"))
            if (orderId != null && _queue.value.any { it.bill.orderId == orderId })
                throw com.tellex.pos.core.PosError(com.tellex.pos.core.L("This table was already billed on this counter.", "इस टेबल का बिल इस काउंटर पर बन चुका है।"))
            check(s.outletId.isNotEmpty()) { "offline copy not bound to an outlet" }
            val k = CounterState.key(series, fy)
            val no = maxOf(s.lastNo[k] ?: 0, packLastNo) + 1
            val bill = make(no)
            check(bill.billNo == no && bill.series == series && bill.fy == fy && bill.id == id) { "offline bill number mismatch" }
            val q = QueuedBill(bill, outletId = s.outletId)
            write(qfile(bill), QueuedBill.serializer(), q)
            setState(s.copy(series = series, lastNo = s.lastNo + (k to no)))
            _queue.value = (_queue.value + q).sortedWith(compareBy({ it.bill.fy }, { it.bill.billNo }))
            // the cached running order is billed: it must not be offered again
            if (orderId != null && _running.value.any { it.order.id == orderId }) {
                val list = _running.value.filterNot { it.order.id == orderId }
                write(File(dir, "running.bin"), ListSerializer(OrderDto.serializer()), list); _running.value = list
            }
            Added(bill, true)
        }
    }

    /** The cloud has these bills (saved now or before): forget them, but remember their ids for a while. */
    suspend fun uploaded(ids: Collection<UUID>) = withContext(Dispatchers.IO) {
        lock.withLock {
            val gone = _queue.value.filter { it.bill.id in ids }
            gone.forEach { qfile(it.bill).delete() }
            val s = _state.value
            setState(s.copy(uploadedIds = (s.uploadedIds + gone.map { it.bill.id.toString() }).takeLast(500)))
            _queue.value = _queue.value - gone.toSet()
            // their orders are settled in the cloud: never offer them again from an older copy
            val orders = gone.mapNotNull { it.bill.orderId }.toSet()
            if (orders.isNotEmpty() && _running.value.any { it.order.id in orders }) {
                val list = _running.value.filterNot { it.order.id in orders }
                write(File(dir, "running.bin"), ListSerializer(OrderDto.serializer()), list); _running.value = list
            }
        }
    }

    suspend fun failed(id: UUID, message: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            _queue.value = _queue.value.map { q ->
                if (q.bill.id != id) q else q.copy(status = QueuedBill.FAILED, message = message.take(300), attempts = q.attempts + 1).also { write(qfile(it.bill), QueuedBill.serializer(), it) }
            }
        }
    }

    /**
     * The device is registered to [outletId]. If its offline copy was of another outlet, that copy is dropped so it can
     * never bill with the wrong menu; bills not yet uploaded stay and are shown until sent or checked.
     */
    suspend fun bindOutlet(outletId: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val s = _state.value
            if (s.outletId == outletId) return@withLock
            if (s.outletId.isNotEmpty()) {
                File(dir, "pack.bin").delete(); File(dir, "running.bin").delete()
                _pack.value = null; _running.value = emptyList()
            }
            setState(s.copy(outletId = outletId, unconfirmed = emptyMap()))
        }
    }
}
