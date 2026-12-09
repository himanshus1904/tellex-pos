package com.tellex.pos.print

import com.tellex.pos.core.Block
import com.tellex.pos.core.DocBuilder
import com.tellex.pos.core.ReceiptDoc

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.tellex.pos.core.L
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.OrderItem
import com.tellex.pos.data.db.PrintJob
import com.tellex.pos.data.db.PrintStatus
import com.tellex.pos.data.db.Printer
import com.tellex.pos.di.AppScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persistent print queue. Jobs are written to the DB (inside the business transaction), then
 * processed one at a time with retries. A missing / offline printer never blocks billing.
 */
@Singleton
class PrintManager @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val db: AppDatabase,
    private val docs: DocFactory,
    @AppScope private val scope: CoroutineScope,
) {
    private val json = Json { ignoreUnknownKeys = true; classDiscriminator = "k" }
    private val mutex = Mutex()
    private val _events = MutableSharedFlow<L>(extraBufferCapacity = 8)
    val events: SharedFlow<L> = _events
    val failedJobs: Flow<List<PrintJob>> = db.prints().failed()

    private suspend fun kitchenPrinter(kitchenId: Long?): Printer? {
        val k = kitchenId?.let { db.masters().kitchen(it) }
        return k?.printerId?.let { db.masters().printer(it) }?.takeIf { it.active } ?: db.masters().billPrinter()
    }

    private suspend fun insert(printer: Printer?, title: String, doc: ReceiptDoc, copies: Int = 1) {
        if (printer == null) return // no printer configured: nothing to queue (preview still available)
        val now = System.currentTimeMillis()
        repeat(copies.coerceIn(1, 3)) {
            db.prints().insert(PrintJob(printerId = printer.id, title = title, docJson = json.encodeToString(doc), createdAt = now, updatedAt = now))
        }
    }

    suspend fun enqueueKot(kotId: Long, reprint: Boolean = false) {
        val kot = db.orders().kot(kotId) ?: return
        val pos = db.settings().pos()
        if (!reprint && pos?.autoPrintKot == false) return
        if (!reprint && !printsKots(kot.kitchenId)) return // section uses the kitchen screen only
        val doc = docs.kot(kotId, reprint) ?: return
        insert(kitchenPrinter(kot.kitchenId), "KOT #${kot.kotNo}", doc, if (reprint) 1 else pos?.kotCopies ?: 1)
    }

    suspend fun enqueueCancelSlip(kotId: Long, items: List<OrderItem>, reason: String) {
        val kot = db.orders().kot(kotId) ?: return
        if (!printsKots(kot.kitchenId)) return // the kitchen screen shows the cancellation instead
        val doc = docs.cancelSlip(kotId, items, reason) ?: return
        insert(kitchenPrinter(kot.kitchenId), "Cancel KOT #${kot.kotNo}", doc)
    }

    private suspend fun printsKots(kitchenId: Long?) = kitchenId == null || db.masters().kitchen(kitchenId)?.printKot != false

    suspend fun enqueueBill(billId: Long, duplicate: Boolean, copies: Int) {
        val b = db.bills().get(billId) ?: return
        val doc = docs.bill(billId, duplicate) ?: return
        db.bills().update(b.copy(printCount = b.printCount + 1))
        insert(db.masters().billPrinter(), "Bill ${b.billLabel}", doc, copies)
    }

    suspend fun enqueueDoc(title: String, doc: ReceiptDoc, printerId: Long? = null) {
        val p = printerId?.let { db.masters().printer(it) } ?: db.masters().billPrinter()
        if (p == null) { _events.tryEmit(L("No bill printer set. Add one in More → Printers.", "कोई बिल प्रिंटर सेट नहीं। More → प्रिंटर में जोड़ें।")); return }
        insert(p, title, doc)
        kick()
    }

    private suspend fun loadLogo(): Bitmap? {
        val path = db.settings().profile()?.logoPath ?: return null
        val f = File(path)
        return if (f.exists()) BitmapFactory.decodeFile(f.absolutePath) else null
    }

    suspend fun preview(doc: ReceiptDoc, paperMm: Int = 80): Bitmap = ReceiptRenderer.render(doc, ReceiptRenderer.widthPx(paperMm), loadLogo())

    suspend fun billPreview(billId: Long): Bitmap? {
        val doc = docs.bill(billId, duplicate = false) ?: return null
        val mm = db.masters().billPrinter()?.paperWidthMm ?: 80
        return preview(doc, mm)
    }

    /** Sends a test page right now (bypasses queue) and reports the real error. */
    suspend fun testPrint(p: Printer) {
        val bmp = ReceiptRenderer.render(docs.testPage(p.name, p.paperWidthMm), ReceiptRenderer.widthPx(p.paperWidthMm), loadLogo())
        Transports.send(ctx, p, EscPos.fromBitmap(bmp))
    }

    suspend fun retryFailed() { db.prints().retryAllFailed(); kick() }
    suspend fun discard(jobId: Long) = db.prints().delete(jobId)

    fun kick() {
        scope.launch { process() }
    }

    private suspend fun process() = mutex.withLock {
        db.prints().purgeDone(System.currentTimeMillis() - 3L * 24 * 3600 * 1000)
        val logo = loadLogo()
        while (true) {
            val job = db.prints().pending().firstOrNull() ?: break
            val printer = job.printerId?.let { db.masters().printer(it) }
            if (printer == null || !printer.active) {
                db.prints().update(job.copy(status = PrintStatus.FAILED, lastError = "Printer removed", updatedAt = System.currentTimeMillis()))
                continue
            }
            try {
                val doc = json.decodeFromString<ReceiptDoc>(job.docJson)
                val bmp = ReceiptRenderer.render(doc, ReceiptRenderer.widthPx(printer.paperWidthMm), logo)
                Transports.send(ctx, printer, EscPos.fromBitmap(bmp))
                db.prints().update(job.copy(status = PrintStatus.DONE, attempts = job.attempts + 1, updatedAt = System.currentTimeMillis()))
            } catch (e: Exception) {
                val attempts = job.attempts + 1
                val msg = (e as? PrinterException)?.let { L(it.userMessageEn, it.userMessageHi) }
                    ?: L("Printing failed: ${e.message ?: "unknown error"}", "प्रिंट नहीं हुआ: ${e.message ?: ""}")
                if (attempts >= 3) {
                    db.prints().update(job.copy(status = PrintStatus.FAILED, attempts = attempts, lastError = msg.en.take(200), updatedAt = System.currentTimeMillis()))
                    _events.tryEmit(msg)
                } else {
                    db.prints().update(job.copy(attempts = attempts, lastError = msg.en.take(200), updatedAt = System.currentTimeMillis()))
                    delay(1500L * attempts)
                }
            }
        }
    }
}
