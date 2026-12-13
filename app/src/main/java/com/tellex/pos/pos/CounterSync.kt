package com.tellex.pos.pos

import android.util.Log
import com.tellex.pos.cloudproto.OfflineSeries
import com.tellex.pos.cloudproto.OfflineUploadReq
import com.tellex.pos.core.L
import com.tellex.pos.device.DeviceStore
import com.tellex.pos.di.AppScope
import com.tellex.pos.net.ApiException
import com.tellex.pos.net.Cloud
import com.tellex.pos.net.Live
import com.tellex.pos.net.NetworkException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps a counter ready to bill without the internet, and sends what it billed offline once the internet is back:
 *  - the [CounterStore] pack (menu, tables, rules, staff, printers) is refreshed on start, when the website changes the
 *    menu, floor or day, and every 30 minutes;
 *  - running orders are copied when the floor changes, so a table can still be billed if the internet drops;
 *  - offline bills are uploaded in batches as soon as the cloud answers, oldest first; a bill the cloud refused stays
 *    on the device (shown to the cashier) and is tried again every 10 minutes.
 */
@Singleton
class CounterSync @Inject constructor(
    private val api: PosApi,
    private val cloud: Cloud,
    private val live: Live,
    private val device: DeviceStore,
    private val store: CounterStore,
    @AppScope private val scope: CoroutineScope,
) {
    private val kick = Channel<Set<String>>(Channel.CONFLATED)
    private val busy = Mutex()
    private var job: Job? = null
    private var lastPackAt = 0L
    private var lastRunningAt = 0L
    private var lastFailedTry = 0L

    private val _notes = MutableSharedFlow<L>(extraBufferCapacity = 16)
    /** For the cashier: "C1/24-25/0007 was saved; check it: …" and upload problems. */
    val notes: SharedFlow<L> = _notes

    @Synchronized fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            store.load()
            launch { live.changes.collect { kick.trySend(it) } }
            launch { cloud.online.filter { it }.collect { kick.trySend(setOf(Live.ALL)) } }
            kick.trySend(setOf(Live.ALL))
            while (isActive) {
                val topics = withTimeoutOrNull(30_000) { kick.receive() } ?: emptySet()
                runCatching { round(topics) }.onFailure { if (it is CancellationException) throw it; Log.w("DineX", "counter sync", it) }
            }
        }
    }

    @Synchronized fun stop() { job?.cancel(); job = null }

    /** Upload now (the cashier tapped "Send now"). */
    fun poke() { kick.trySend(setOf("upload")) }

    private suspend fun round(topics: Set<String>) = busy.withLock {
        if (device.current?.isCounter != true) return@withLock
        val now = System.currentTimeMillis()
        val all = Live.ALL in topics
        try {
            upload()
            // tables come with "floor", which every KOT also sends: at most every 5 minutes for that
            if (all || "menu" in topics || "day" in topics || ("floor" in topics && now - lastPackAt > 5 * 60_000) || now - lastPackAt > 30 * 60_000) refreshPack()
            if (all || "floor" in topics || "bills" in topics || now - lastRunningAt > 5 * 60_000) {
                val fetchedAt = System.currentTimeMillis()
                store.saveRunning(api.running(), fetchedAt); lastRunningAt = fetchedAt
            }
            if (cloud.lastContact > 0) store.contact(cloud.lastContact, cloud.clockSkew)
        } catch (e: NetworkException) {
            // offline: the next ping or the 30-second tick tries again
        }
    }

    private suspend fun refreshPack() {
        val p = api.pack(store.pack.value?.version)
        if (p != null) { store.savePack(p); device.setTheme(p.theme) }
        lastPackAt = System.currentTimeMillis()
    }

    private suspend fun upload() {
        val now = System.currentTimeMillis()
        val retryFailed = now - lastFailedTry > 10 * 60_000
        val outlet = device.current?.outletId ?: return
        // a bill made for another outlet (the device was moved) is never sent here; it stays listed for the admin
        val todo = store.queue.value.filter { it.outletId == outlet && (it.status == QueuedBill.PENDING || retryFailed) }
        if (todo.isEmpty()) return
        if (retryFailed) lastFailedTry = now
        todo.chunked(OfflineSeries.MAX_BATCH).forEach { batch ->
            val pendingAfter = store.queue.value.size - batch.size
            val res = try {
                api.uploadOffline(OfflineUploadReq(batch.map { it.bill }, pendingAfter)).results
            } catch (e: ApiException) {
                // the whole batch was refused (too large, a bad bill): send one at a time so one bill cannot hold up the rest
                if (batch.size == 1) { store.failed(batch[0].bill.id, e.msg.en); _notes.tryEmit(L("Bill ${batch[0].bill.label} could not be sent: ${e.msg.en}", "बिल ${batch[0].bill.label} नहीं भेजा जा सका: ${e.msg.hi}")); return@forEach }
                batch.flatMap { q ->
                    try { api.uploadOffline(OfflineUploadReq(listOf(q.bill), store.queue.value.size - 1)).results }
                    catch (e2: ApiException) { store.failed(q.bill.id, e2.msg.en); emptyList() }
                }
            }
            val done = res.filter { it.status == "SAVED" || it.status == "ALREADY" }
            store.uploaded(done.map { it.id })
            val labels = batch.associate { it.bill.id to it.bill.label }
            done.filter { it.review.isNotBlank() }.forEach { r ->
                _notes.tryEmit(L("Bill ${labels[r.id]} was saved. Please check it in the website: ${r.review}", "बिल ${labels[r.id]} सेव हो गया। वेबसाइट में जाँचें: ${r.review}"))
            }
            res.filter { it.status == "FAILED" }.forEach { r ->
                store.failed(r.id, r.message)
                _notes.tryEmit(L("Bill ${labels[r.id]} could not be sent: ${r.message}", "बिल ${labels[r.id]} नहीं भेजा जा सका: ${r.message}"))
            }
        }
    }
}
