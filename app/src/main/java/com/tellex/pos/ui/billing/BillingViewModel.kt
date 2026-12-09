package com.tellex.pos.ui.billing

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.tellex.pos.core.Discount
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.PosError
import com.tellex.pos.data.db.Bill
import com.tellex.pos.data.db.Customer
import com.tellex.pos.data.db.PayMode
import com.tellex.pos.data.db.Payment
import com.tellex.pos.data.db.RestaurantProfile
import com.tellex.pos.data.repo.BillingRepository
import com.tellex.pos.data.repo.CustomerRepository
import com.tellex.pos.data.repo.SettingsRepository
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Session
import com.tellex.pos.domain.model.BillLine
import com.tellex.pos.domain.model.BillPreview
import com.tellex.pos.domain.model.ChargeLine
import com.tellex.pos.domain.model.PayInput
import com.tellex.pos.domain.model.TaxRowDto
import com.tellex.pos.print.PrintManager
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.ApprovalController
import com.tellex.pos.ui.BaseViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject

/** Unified view of what is shown on screen, whether from a live preview or a saved bill. */
data class BillView(
    val lines: List<BillLine>, val charges: List<ChargeLine>, val itemsGross: Long, val discount: Long,
    val rows: List<TaxRowDto>, val roundOff: Long, val total: Long, val ncValue: Long, val title: String,
)

sealed interface BillingNav { data class Done(val change: Long) : BillingNav; data object Back : BillingNav }

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class BillingViewModel @Inject constructor(
    saved: SavedStateHandle,
    @ApplicationContext private val ctx: Context,
    private val billing: BillingRepository,
    private val customers: CustomerRepository,
    private val settings: SettingsRepository,
    private val printer: PrintManager,
    private val approvals: ApprovalController,
    val session: Session,
    events: AppEvents,
) : BaseViewModel(events) {
    val orderIds: List<Long> = saved.get<String>("orders").orEmpty().split(",").mapNotNull { it.toLongOrNull() }
    val quick: Boolean = saved.get<Boolean>("quick") ?: false
    val billId = MutableStateFlow(saved.get<Long>("billId")?.takeIf { it > 0 })
    private val requestId = UUID.randomUUID().toString()

    val profile: StateFlow<RestaurantProfile?> = settings.profile.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val preview = MutableStateFlow<BillPreview?>(null)
    val discount = MutableStateFlow<Discount?>(null)
    val discountReason = MutableStateFlow("")
    val bill: StateFlow<Bill?> = billId.flatMapLatest { id -> if (id == null) flowOf(null) else billing.billFlow(id) }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val payments: StateFlow<List<Payment>> = billId.flatMapLatest { id -> if (id == null) flowOf(emptyList()) else billing.paymentsFlow(id) }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val nav = MutableSharedFlow<BillingNav>(extraBufferCapacity = 2)
    val previewImage = MutableStateFlow<Bitmap?>(null)

    init { if (billId.value == null) refreshPreview() }

    fun refreshPreview() = launchSafe(single = false) {
        if (orderIds.isEmpty()) throw PosError(L("No order selected.", "कोई ऑर्डर नहीं चुना।"))
        preview.value = billing.preview(orderIds, discount.value)
    }

    fun view(b: Bill?, p: BillPreview?): BillView? = when {
        b != null -> BillView(billing.lines(b), billing.charges(b), b.itemsGross, b.discount, billing.taxRows(b), b.roundOff, b.total, b.ncValue, b.billLabel)
        p != null -> BillView(p.lines, p.charges, p.tax.itemsGross, p.tax.discount, p.tax.rows.map { TaxRowDto(it.taxBps, it.taxable, it.cgst, it.sgst, it.igst) }, p.tax.roundOff, p.tax.grandTotal, p.ncValue, "")
        else -> null
    }

    fun setDiscount(d: Discount?, reason: String) {
        discount.value = d
        discountReason.value = reason
        refreshPreview()
    }

    private suspend fun needsDiscountApproval(): Boolean {
        val p = preview.value ?: return false
        if (p.tax.discount == 0L || session.can(Perm.HIGH_DISCOUNT)) return false
        val limit = settings.posNow().cashierMaxDiscountBps
        return p.tax.itemsGross > 0 && p.tax.discount * 10000 / p.tax.itemsGross > limit
    }

    private fun withDiscountApproval(block: suspend (String?) -> Unit) = viewModelScope.launch {
        if (needsDiscountApproval()) approvals.require(Perm.HIGH_DISCOUNT) { t -> launchSafe { block(t) } }
        else launchSafe { block(null) }
    }

    /** Dine-in: print bill now, collect payment later. */
    fun printBill() = withDiscountApproval { token ->
        val id = billing.createBill(orderIds, discount.value, discountReason.value, token)
        billId.value = id
        events.info(L("Bill printed", "बिल प्रिंट हो गया"))
    }

    /**
     * Settle an existing bill, or bill+settle in one go for quick orders. Each needed approval
     * (discount above limit, credit above limit) is asked for separately, one after the other.
     */
    fun pay(lines: List<PayInput>, change: Long) {
        viewModelScope.launch {
            val creditLine = lines.firstOrNull { it.mode == PayMode.CREDIT }
            val needCredit = creditLine != null && !session.can(Perm.CREDIT_OVER_LIMIT) &&
                customers.get(creditLine.customerId ?: 0)?.let { c -> c.creditLimit > 0 && c.outstanding + creditLine.amount > c.creditLimit } == true
            val existing = billId.value
            val needDiscount = existing == null && needsDiscountApproval()
            fun finish(dt: String?, ct: String?) = launchSafe {
                if (existing != null) billing.settle(existing, lines, requestId, ct)
                else billId.value = billing.billAndSettle(orderIds, discount.value, discountReason.value, lines, requestId, dt, ct)
                done(change)
            }
            fun withCredit(dt: String?) { if (needCredit) approvals.require(Perm.CREDIT_OVER_LIMIT) { ct -> finish(dt, ct) } else finish(dt, null) }
            if (needDiscount) approvals.require(Perm.HIGH_DISCOUNT) { dt -> withCredit(dt) } else withCredit(null)
        }
    }

    private suspend fun done(change: Long) {
        events.info(L("Payment received", "भुगतान मिल गया"))
        // the bill message (if switched on) was queued by BillingRepository.settle in the same transaction
        nav.emit(BillingNav.Done(change))
    }

    fun voidBill(reason: String, reopen: Boolean) = approvals.require(Perm.VOID_BILL) { token ->
        launchSafe {
            val id = billId.value ?: return@launchSafe
            billing.voidBill(id, reason, reopen, token)
            events.info(L("Bill cancelled", "बिल रद्द हो गया"))
            nav.emit(BillingNav.Back)
        }
    }

    fun reprint() = launchSafe { billId.value?.let { billing.reprint(it); events.info(L("Sent to printer", "प्रिंटर को भेजा")) } }

    fun showPreview() = launchSafe(single = false) { billId.value?.let { previewImage.value = printer.billPreview(it) } }

    fun share() = launchSafe(single = false) {
        val id = billId.value ?: return@launchSafe
        val bmp = printer.billPreview(id) ?: return@launchSafe
        val b = bill.value
        val uri = withContext(Dispatchers.IO) {
            val dir = File(ctx.cacheDir, "shared").apply { mkdirs() }
            dir.listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 3_600_000) it.delete() }
            val f = File(dir, "bill_${b?.billLabel?.replace(Regex("[^A-Za-z0-9]"), "_") ?: id}.png")
            f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"; putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TEXT, "Bill ${b?.billLabel ?: ""} - ${Money.format(b?.total ?: 0)}. Thank you!")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(send, "Share bill").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun customerSearch(q: String, creditOnly: Boolean): Flow<List<Customer>> = customers.search(q)
}
