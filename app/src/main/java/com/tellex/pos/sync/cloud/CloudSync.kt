package com.tellex.pos.sync.cloud

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.tellex.pos.cloudproto.AckReq
import com.tellex.pos.cloudproto.ChangeDto
import com.tellex.pos.cloudproto.HelloRes
import com.tellex.pos.cloudproto.PushReq
import com.tellex.pos.cloudproto.PushRes
import com.tellex.pos.cloudproto.RowDto
import com.tellex.pos.cloudproto.SnapshotFinishReq
import com.tellex.pos.cloudproto.SnapshotFinishRes
import com.tellex.pos.cloudproto.SnapshotRes
import com.tellex.pos.cloudproto.SnapshotStartReq
import com.tellex.pos.data.SecretBox
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.SyncState
import com.tellex.pos.data.repo.LicenseRepository
import com.tellex.pos.di.AppScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Uploads this device's changes to Tellex Cloud while the cloud switch is on. Billing never waits for it:
 * changes are logged by database triggers and sent in the background; offline time is caught up later.
 *
 * Order of work each round: hello (are we still the main device? new licence key?), first full snapshot if
 * not done yet, then the change log in order, then portal changes to apply.
 */
@Singleton
class CloudSync @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val db: AppDatabase,
    private val license: LicenseRepository,
    private val online: com.tellex.pos.data.repo.OnlineOrderRepository,
    @AppScope private val scope: CoroutineScope,
) {
    private val dao get() = db.sync()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val lock = Mutex()
    private val started = AtomicBoolean(false)

    data class Status(val running: Boolean = false, val lastError: String = "", val lastOkAt: Long = 0)
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    /** Handlers for portal changes (menu, prices, staff); filled in by later features. Unknown kinds are acknowledged as unsupported. */
    val changeHandlers = HashMap<String, suspend (ChangeDto) -> String>()

    companion object {
        const val BATCH = 300
        const val MAX_BATCH_CHARS = 4_000_000
        private const val IDLE_MS = 60_000L
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            launch { dao.stateFlow().distinctUntilChanged().collect { kick() } }
            launch { dao.maxSeqFlow().collect { kick() } }
            runCatching {
                ctx.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = kick()
                })
            }
            launch { onlineLoop() }
            launch { db.online().pendingActionsFlow().collect { if (it > 0) runCatching { sendActions() } } }
            launch { while (true) { kotlinx.coroutines.delay(15_000); runCatching { sendActions(); online.reconcile() } } }
            var failures = 0
            while (true) {
                val ok = runCatching { syncOnce() }.onFailure { android.util.Log.w("TellexCloud", "sync: ${it.message}") }.getOrDefault(false)
                failures = if (ok) 0 else (failures + 1).coerceAtMost(6)
                val wait = if (failures == 0) IDLE_MS else (5_000L shl failures).coerceAtMost(5 * 60_000L)
                withTimeoutOrNull(wait) { wake.receive() }
                // let a burst of changes (one bill = many rows) settle into one upload
                withTimeoutOrNull(1_500) { while (true) wake.receive() }
            }
        }
    }

    fun kick() { wake.trySend(Unit) }

    private fun client(st: SyncState): CloudClient? {
        val token = SecretBox.open(st.deviceTokenEnc)
        return if (token.isEmpty()) null else CloudClient(st.cloudUrl, "Device $token")
    }

    /** One round. Returns false when something failed (retried with back-off). */
    suspend fun syncOnce(): Boolean = lock.withLock {
        val st = dao.state() ?: return@withLock true
        if (!st.enabled) return@withLock true
        val c = client(st) ?: run { fail(st, "The cloud link was set up on another device. Connect again."); return@withLock false }
        _status.value = _status.value.copy(running = true)
        try {
            val hello = c.get("/v1/device/hello", HelloRes.serializer())
            if (!hello.current || hello.epoch != st.epoch) {
                // another device took over this outlet: stop writing at once
                dao.upsertState(st.copy(enabled = false, lastError = "Another device is now the main device for ${st.outletName}.", updatedAt = System.currentTimeMillis()))
                return@withLock false
            }
            applyLicence(hello.licenseKey)
            val addons = hello.addons.map { it.trim().uppercase() }.filter { Regex("^[A-Z_]{2,20}$").matches(it) }.sorted().joinToString(",")
            dao.state()?.let { if (it.addons != addons) dao.upsertState(it.copy(addons = addons)) }
            var s = dao.state()!!
            if (!s.backfillDone) { snapshot(c, s); s = dao.state()!! }
            push(c, s)
            pullChanges(c)
            dao.upsertState(dao.state()!!.copy(lastPushAt = System.currentTimeMillis(), lastError = ""))
            _status.value = Status(false, "", System.currentTimeMillis())
            true
        } catch (e: CloudError) {
            if (e.code == "DEVICE_REPLACED" || e.status == 401) {
                dao.upsertState(st.copy(enabled = false, lastError = if (e.code == "DEVICE_REPLACED") e.message else "This device was disconnected from the cloud. Connect again.", updatedAt = System.currentTimeMillis()))
            } else fail(dao.state() ?: st, e.message)
            false
        } finally {
            _status.value = _status.value.copy(running = false)
        }
    }

    private suspend fun fail(st: SyncState, msg: String) {
        dao.upsertState(st.copy(lastError = msg.take(300), updatedAt = System.currentTimeMillis()))
        _status.value = _status.value.copy(lastError = msg)
    }

    private suspend fun applyLicence(key: String) {
        if (key.isBlank()) return
        val current = db.license().get()?.keyText
        if (current == key) return
        runCatching { license.activate(key, fromCloud = true) }.onFailure { android.util.Log.i("TellexCloud", "cloud key not applied: ${it.message}") }
    }

    private fun maxSeq(): Long = db.query("SELECT COALESCE(MAX(seq), 0) FROM sync_log", null).use { if (it.moveToFirst()) it.getLong(0) else 0 }

    /**
     * First upload (and after a restore): every synced row, as it is now. Rows the cloud still has but this device
     * does not are removed by the cloud at the end. Changes made meanwhile are in the log and go next.
     */
    private suspend fun snapshot(c: CloudClient, st: SyncState) {
        val codec = RowCodec(db.openHelper.readableDatabase)
        val seq = maxSeq()
        val snap = st.snapshot.ifEmpty {
            c.post("/v1/sync/snapshot/start", SnapshotStartReq(st.epoch, seq), SnapshotStartReq.serializer(), SnapshotRes.serializer()).snapshot
                .also { dao.upsertState(st.copy(snapshot = it)) }
        }
        val batch = ArrayList<RowDto>(); var chars = 0
        suspend fun flush() {
            if (batch.isEmpty()) return
            c.post("/v1/sync/push", PushReq(st.epoch, seq, snap, 0, batch.toList()), PushReq.serializer(), PushRes.serializer())
            batch.clear(); chars = 0
        }
        for (t in codec.syncedTables()) {
            var offset = 0
            while (true) {
                val page = codec.page(t, offset, 200)
                for ((k, d) in page) {
                    val size = d.toString().length
                    if (size > 60_000) continue // one oversized row must not block the whole upload
                    if (batch.size >= BATCH || chars + size > MAX_BATCH_CHARS) flush()
                    batch += RowDto(t, k, "U", seq, d); chars += size
                }
                if (page.size < 200) break
                offset += page.size
            }
        }
        flush()
        c.post("/v1/sync/snapshot/finish", SnapshotFinishReq(st.epoch, snap), SnapshotFinishReq.serializer(), SnapshotFinishRes.serializer())
        val now = dao.state()!!
        dao.upsertState(now.copy(backfillDone = true, snapshot = "", confirmedSeq = maxOf(now.confirmedSeq, seq), updatedAt = System.currentTimeMillis()))
        dao.trim(seq)
    }

    /** The change log, oldest first. Each changed row is sent once per batch, as it is now. */
    private suspend fun push(c: CloudClient, st0: SyncState) {
        val codec = RowCodec(db.openHelper.readableDatabase)
        var st = st0
        repeat(200) {
            val log = dao.after(st.confirmedSeq, 1000)
            if (log.isEmpty()) return
            val toSeq = log.last().seq
            // latest operation per row, in order of first change
            val latest = LinkedHashMap<Pair<String, String>, String>()
            log.forEach { latest[it.tbl to it.rowKey] = it.op }
            val picked = ArrayList<Pair<Pair<String, String>, kotlinx.serialization.json.JsonObject?>>()
            val handled = HashSet<Pair<String, String>>()
            var chars = 0; var cut = false
            for ((key, op) in latest) {
                val d = if (op == "D") null else codec.read(key.first, key.second)
                val size = d?.toString()?.length ?: 50
                if (size > 60_000) { handled += key; android.util.Log.w("TellexCloud", "row too large to upload: ${key.first}/${key.second}"); continue }
                if (picked.size >= BATCH || chars + size > MAX_BATCH_CHARS) { cut = true; break }
                picked += key to d; handled += key; chars += size
            }
            // a cut batch confirms only the log entries it fully covered
            val upTo = if (!cut) toSeq else log.takeWhile { (it.tbl to it.rowKey) in handled }.lastOrNull()?.seq ?: st.confirmedSeq
            val rows = picked.map { (k, d) -> if (d == null) RowDto(k.first, k.second, "D", upTo) else RowDto(k.first, k.second, "U", upTo, d) }
            val pending = dao.pending(st.confirmedSeq).toLong()
            val res = c.post("/v1/sync/push", PushReq(st.epoch, upTo, "", pending, rows), PushReq.serializer(), PushRes.serializer())
            val confirmed = minOf(res.confirmedSeq, upTo)
            st = dao.state()!!.copy(confirmedSeq = maxOf(st.confirmedSeq, confirmed))
            dao.upsertState(st)
            dao.trim(st.confirmedSeq)
            if (confirmed <= st0.confirmedSeq && rows.isEmpty()) return
        }
    }

    // ---------------- Zomato / Swiggy orders ----------------

    /**
     * Long-polls the cloud for online orders (answers at once when one arrives, otherwise after ~25 s), saves them, then
     * acknowledges what was saved. The cursor only moves past orders that are safely stored, so none can be skipped.
     */
    private suspend fun onlineLoop() {
        var failures = 0
        while (true) {
            val st = dao.state()
            val c = st?.takeIf { it.enabled }?.let { client(it) }
            if (st == null || c == null) { kotlinx.coroutines.delay(10_000); continue }
            try {
                pollOnline(c, st, 25)
                failures = 0
            } catch (e: CloudError) {
                failures = (failures + 1).coerceAtMost(6)
                kotlinx.coroutines.delay((2_000L shl failures).coerceAtMost(60_000L))
            } catch (e: Exception) {
                android.util.Log.e("TellexOnline", "online loop", e)
                kotlinx.coroutines.delay(10_000)
            }
        }
    }

    /** One round of the online-order feed: fetch (waiting up to [waitSecs]), save, acknowledge, advance. */
    suspend fun pollOnline(waitSecs: Int) { val st = dao.state()?.takeIf { it.enabled } ?: return; pollOnline(client(st) ?: return, st, waitSecs) }

    private suspend fun pollOnline(c: CloudClient, st: SyncState, waitSecs: Int) {
        val feed = c.get("/v1/device/orders?wait=$waitSecs&cursor=" + java.net.URLEncoder.encode(st.onlineCursor, "UTF-8"), com.tellex.pos.cloudproto.AggFeed.serializer())
        if (feed.orders.isEmpty()) return
        val saved = online.ingest(feed.orders)
        if (saved.isNotEmpty()) c.post("/v1/device/orders/ack", com.tellex.pos.cloudproto.AggAckReq(saved), com.tellex.pos.cloudproto.AggAckReq.serializer(), Unit.serializer())
        if (saved.size == feed.orders.size) dao.state()?.let { dao.upsertState(it.copy(onlineCursor = feed.cursor)) }
    }

    // ---------------- online store controls (need the internet) ----------------

    private suspend fun connected(): CloudClient {
        val st = dao.state()?.takeIf { it.enabled } ?: throw CloudError(0, "OFF", "Turn on the cloud first (More → Cloud & owner app).")
        return client(st) ?: throw CloudError(0, "OFF", "Connect the cloud again (More → Cloud & owner app).")
    }

    suspend fun storeToggle(open: Boolean, actor: String) {
        connected().post("/v1/device/store", com.tellex.pos.cloudproto.StoreToggleReq("ALL", open, actor), com.tellex.pos.cloudproto.StoreToggleReq.serializer(), Unit.serializer())
    }

    suspend fun itemsToggle(codes: List<String>, available: Boolean, actor: String) {
        connected().post("/v1/device/items", com.tellex.pos.cloudproto.ItemToggleReq(codes, available, actor), com.tellex.pos.cloudproto.ItemToggleReq.serializer(), Unit.serializer())
    }

    /** Uploads pending changes first, so the menu sent is the one on this device. */
    suspend fun pushMenu(actor: String) {
        syncOnce()
        connected().post("/v1/device/menu", com.tellex.pos.cloudproto.StoreToggleReq("ALL", true, actor), com.tellex.pos.cloudproto.StoreToggleReq.serializer(), kotlinx.serialization.json.JsonObject.serializer())
    }

    private val actionLock = Mutex()

    /** Sends queued accept / reject / ready to the cloud. A "state" refusal is final (the feed brings the real state). */
    suspend fun sendActions() = actionLock.withLock {
        val st = dao.state()?.takeIf { it.enabled } ?: return@withLock
        val c = client(st) ?: return@withLock
        for (a in online.pendingActions()) {
            try {
                c.post("/v1/device/orders/${a.cloudId}/action", com.tellex.pos.cloudproto.AggActionReq(a.action, a.prepMinutes, a.reason, a.actor, a.requestId),
                    com.tellex.pos.cloudproto.AggActionReq.serializer(), com.tellex.pos.cloudproto.AggActionRes.serializer())
                online.actionDone(a)
            } catch (e: CloudError) {
                when {
                    e.network || e.status >= 500 || e.status == 429 -> { online.actionRetry(a, e.message); return@withLock }
                    else -> online.actionDone(a, e.message)
                }
            }
        }
    }

    private suspend fun pullChanges(c: CloudClient) {
        val st = dao.state() ?: return
        val list = c.get("/v1/sync/changes?after=${st.changesAfter}", ListSerializer(ChangeDto.serializer()))
        for (ch in list) {
            val result = runCatching { changeHandlers[ch.kind]?.invoke(ch) ?: "unsupported" }.getOrElse { "error: ${it.message}".take(200) }
            c.post("/v1/sync/changes/ack", AckReq(ch.id, result), AckReq.serializer(), Unit.serializer())
            dao.upsertState(dao.state()!!.copy(changesAfter = ch.id))
        }
    }
}
