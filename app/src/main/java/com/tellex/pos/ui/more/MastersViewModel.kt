package com.tellex.pos.ui.more

import android.content.Context
import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.tellex.pos.core.L
import com.tellex.pos.core.PosError
import com.tellex.pos.data.db.Category
import com.tellex.pos.data.db.DeliveryPerson
import com.tellex.pos.data.db.DiningTable
import com.tellex.pos.data.db.Kitchen
import com.tellex.pos.data.db.MenuItem
import com.tellex.pos.data.db.Printer
import com.tellex.pos.core.Role
import com.tellex.pos.data.db.TableArea
import com.tellex.pos.data.repo.AuthRepository
import com.tellex.pos.data.repo.ImportRow
import com.tellex.pos.data.repo.MasterRepository
import com.tellex.pos.domain.Session
import com.tellex.pos.print.PrintManager
import com.tellex.pos.print.PrinterException
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class MastersViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    val repo: MasterRepository,
    private val auth: AuthRepository,
    private val printer: PrintManager,
    val session: Session,
    events: AppEvents,
) : BaseViewModel(events) {
    private fun <T> s(f: kotlinx.coroutines.flow.Flow<List<T>>) = f.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val kitchens = s(repo.kitchens)
    val printers = s(repo.printers)
    val categories = s(repo.categories)
    val items = s(repo.items)
    val areas = s(repo.areas)
    val tables = s(repo.tables)
    val deliveryPersons = s(repo.deliveryPersons)
    val users = s(auth.allUsers)
    val failedPrints = s(printer.failedJobs)
    val importRows = MutableStateFlow<List<ImportRow>?>(null)

    private val saved = L("Saved", "सेव हो गया")
    fun saveKitchen(k: Kitchen, done: () -> Unit) = launchSafe { repo.saveKitchen(k); events.info(saved); done() }
    fun saveCategory(c: Category, done: () -> Unit) = launchSafe { repo.saveCategory(c); events.info(saved); done() }
    fun saveItem(i: MenuItem, done: () -> Unit) = launchSafe { repo.saveItem(i); events.info(saved); done() }
    fun saveArea(a: TableArea, done: () -> Unit) = launchSafe { repo.saveArea(a); events.info(saved); done() }
    fun saveTable(t: DiningTable, done: () -> Unit) = launchSafe { repo.saveTable(t); events.info(saved); done() }
    fun addTables(areaId: Long, prefix: String, from: Int, count: Int, done: () -> Unit) = launchSafe { repo.addTables(areaId, prefix, from, count); events.info(saved); done() }
    fun saveDelivery(d: DeliveryPerson, done: () -> Unit) = launchSafe { repo.saveDeliveryPerson(d); events.info(saved); done() }
    fun savePrinter(p: Printer, done: () -> Unit) = launchSafe { repo.savePrinter(p); events.info(saved); done() }
    fun saveUser(id: Long?, name: String, phone: String, role: Role, pin: String?, active: Boolean, done: () -> Unit) =
        launchSafe { auth.saveUser(id, name, phone, role, pin, active); events.info(saved); done() }

    fun testPrint(p: Printer) = launchSafe {
        try { printer.testPrint(p); events.info(L("Test page sent. Check the printer.", "टेस्ट पेज भेजा। प्रिंटर देखें।")) }
        catch (e: PrinterException) { throw PosError(L(e.userMessageEn, e.userMessageHi)) }
    }
    fun retryFailed() = launchSafe { printer.retryFailed() }
    fun discardFailed(id: Long) = launchSafe(single = false) { printer.discard(id) }

    suspend fun nextCode() = repo.nextItemCode()
    suspend fun item(id: Long) = repo.item(id)

    fun parseCsv(uri: Uri) = launchSafe {
        val text = withContext(Dispatchers.IO) {
            ctx.contentResolver.openInputStream(uri)?.use { s ->
                val bytes = s.readBytes()
                if (bytes.size > 2_000_000) throw PosError(L("File is too large (max 2 MB).", "फ़ाइल बहुत बड़ी है (अधिकतम 2 MB)।"))
                String(bytes, Charsets.UTF_8)
            } ?: throw PosError(L("Could not open file.", "फ़ाइल नहीं खुली।"))
        }
        val rows = repo.parseItemsCsv(text)
        if (rows.isEmpty()) throw PosError(L("No rows found in file.", "फ़ाइल में कोई पंक्ति नहीं मिली।"))
        importRows.value = rows
    }

    fun importNow(done: () -> Unit) = launchSafe {
        val n = repo.importItems(importRows.value.orEmpty())
        importRows.value = null
        events.info(L("$n items imported", "$n आइटम जोड़े गए"))
        done()
    }

    fun shareTemplate() = launchSafe(single = false) {
        val f = java.io.File(java.io.File(ctx.cacheDir, "shared").apply { mkdirs() }, "tellex_menu_template.csv")
        withContext(Dispatchers.IO) { f.writeText(MasterRepository.CSV_HEADER + "\n101,Paneer Tikka,पनीर टिक्का,Starters,Y,240,250,260,280,280,5,N\n102,Chicken Biryani,,Rice,N,280,,,320,320,,N\n") }
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        val i = android.content.Intent(android.content.Intent.ACTION_SEND).apply { type = "text/csv"; putExtra(android.content.Intent.EXTRA_STREAM, uri); addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        ctx.startActivity(android.content.Intent.createChooser(i, "Menu template").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun copyImage(uri: Uri): String? = try {
        val dir = java.io.File(ctx.filesDir, "images").apply { mkdirs() }
        val f = java.io.File(dir, "item_${System.currentTimeMillis()}.jpg")
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            val bmp = android.graphics.BitmapFactory.decodeStream(input) ?: return null
            val scale = 600f / maxOf(bmp.width, bmp.height)
            val out = if (scale < 1) android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
            f.outputStream().use { out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, it) }
        }
        f.absolutePath
    } catch (e: Exception) { null }
}
