package com.tellex.pos.station

import android.content.Context
import android.util.Base64
import android.util.Log
import com.tellex.pos.cloudproto.CounterPack
import com.tellex.pos.cloudproto.StationJob
import com.tellex.pos.core.L
import com.tellex.pos.core.ReceiptDoc
import com.tellex.pos.device.DeviceStore
import com.tellex.pos.di.AppScope
import com.tellex.pos.net.Live
import com.tellex.pos.net.NetworkException
import com.tellex.pos.pos.PosApi
import com.tellex.pos.print.EscPos
import com.tellex.pos.print.PrinterException
import com.tellex.pos.print.PrinterTarget
import com.tellex.pos.print.ReceiptRenderer
import com.tellex.pos.print.Transports
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A counter is the print station for the network and Bluetooth printers the website assigns to it. It claims jobs
 * (KOTs, bills, slips, reports) from the cloud as soon as a "print" ping arrives, and every few seconds in case a ping
 * was missed; prints them; and reports printed / failed. A job not reported in 45 s is handed out again marked as a
 * reprint, so nothing is lost when this device dies mid-print. While offline it prints its own bills ([printLocal]).
 */
@Singleton
class PrintStation @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val api: PosApi,
    private val live: Live,
    private val device: DeviceStore,
    @AppScope private val scope: CoroutineScope,
) {
    private val printing = Mutex()
    private var job: Job? = null
    private val _problems = MutableSharedFlow<L>(extraBufferCapacity = 8)
    /** Printer errors to show on screen ("Printer 'Kitchen' not reachable…"). */
    val problems: SharedFlow<L> = _problems
    private val _lastError = MutableStateFlow<L?>(null)
    val lastError: StateFlow<L?> = _lastError.asStateFlow()

    @Synchronized fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            launch { live.changes.collect { if ("print" in it || Live.ALL in it) drain() } }
            while (isActive) { drain(); delay(8_000) }
        }
    }

    @Synchronized fun stop() { job?.cancel(); job = null }

    private suspend fun drain() {
        if (device.current?.isCounter != true) return
        printing.withLock {
            repeat(10) {   // at most 10 rounds of 10 jobs, then wait for the next ping
                val jobs = try { api.claim() } catch (e: CancellationException) { throw e } catch (e: NetworkException) { return } catch (e: Exception) {
                    Log.w("Tellex", "print claim failed", e); return
                }
                if (jobs.isEmpty()) return
                jobs.forEach { printJob(it) }
            }
        }
    }

    private suspend fun printJob(j: StationJob) {
        val target = PrinterTarget(j.printerName, j.connection, j.address, j.port)
        val result = runCatching {
            // the cloud's bytes print exactly what the website previews; render locally only if they are missing
            val bytes = if (j.escpos.isNotEmpty()) Base64.decode(j.escpos, Base64.DEFAULT) else render(j.doc, j.paperMm)
            val out = if (j.openDrawer) bytes + DRAWER else bytes
            repeat(j.copies.coerceIn(1, 5)) { send(target, out) }
        }
        val err = result.exceptionOrNull()
        if (err is CancellationException) throw err
        val msg = (err as? PrinterException)?.let { L(it.userMessageEn, it.userMessageHi) }
            ?: err?.let { L("Printer '${j.printerName}' did not print.", "प्रिंटर '${j.printerName}' ने प्रिंट नहीं किया।") }
        _lastError.value = msg
        msg?.let { _problems.tryEmit(it) }
        // report; if that fails the lease runs out and the cloud offers the job again marked "reprint"
        runCatching { api.printed(j.id, err == null, msg?.en.orEmpty()) }
    }

    /** One send, with a hard time limit so a hung printer cannot block the rest. */
    private suspend fun send(t: PrinterTarget, bytes: ByteArray) {
        withTimeoutOrNull(30_000) { Transports.send(ctx, t, bytes) }
            ?: throw PrinterException("Printer '${t.name}' did not answer.", "प्रिंटर '${t.name}' ने जवाब नहीं दिया।")
    }

    private fun render(doc: ReceiptDoc, paperMm: Int): ByteArray = EscPos.fromBitmap(ReceiptRenderer.render(doc, ReceiptRenderer.widthPx(paperMm)))

    /**
     * Prints on this counter's own printers without the cloud (offline bills and KOTs). [kitchenId] null = the bill
     * printer. Returns the problem, if any, so the cashier can reprint.
     */
    suspend fun printLocal(pack: CounterPack, doc: ReceiptDoc, kitchenId: java.util.UUID? = null, copies: Int = 1, openDrawer: Boolean = false): L? {
        val bill = pack.printers.firstOrNull { it.isBill }
        val p = if (kitchenId == null) bill else {
            val route = pack.kitchens.firstOrNull { it.id == kitchenId }
            if (route != null && !route.printKot) return null
            route?.printerId?.let { id -> pack.printers.firstOrNull { it.id == id } } ?: bill
        } ?: return L("No printer on this device for this. Set it up in the website: Printers.", "इसके लिए इस डिवाइस पर प्रिंटर नहीं है। वेबसाइट में सेट करें: प्रिंटर।")
        return printing.withLock {
            try {
                val bytes = render(doc, p.paperMm).let { if (openDrawer) it + DRAWER else it }
                repeat(copies.coerceIn(1, 5)) { send(PrinterTarget(p.name, p.connection, p.address, p.port), bytes) }
                null
            } catch (e: CancellationException) { throw e } catch (e: PrinterException) { L(e.userMessageEn, e.userMessageHi) }
            catch (e: Exception) { L("Printer '${p.name}' did not print.", "प्रिंटर '${p.name}' ने प्रिंट नहीं किया।") }
        }
    }

    companion object {
        /** ESC p 0: pulse the cash drawer connected to the printer. */
        val DRAWER = byteArrayOf(0x1B, 0x70, 0x00, 0x19, 0xFA.toByte())
    }
}
