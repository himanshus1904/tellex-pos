package com.tellex.pos.pos

import com.tellex.pos.cloudproto.*
import com.tellex.pos.net.Cloud
import com.tellex.pos.net.wireJson
import io.ktor.http.HttpMethod
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.jsonObject
import java.net.URLEncoder
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** The POS calls of this app, one function per cloud endpoint (see cloud PosApi.kt / Server.kt). */
@Singleton
class PosApi @Inject constructor(private val cloud: Cloud) {
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // ---------------------------------------------------------------- device and staff
    suspend fun hello(pendingOffline: Int? = null): DeviceHelloV2 = cloud.get("/v1/device/hello2" + (pendingOffline?.let { "?pending=$it" } ?: ""))
    suspend fun staff(): List<StaffBrief> = cloud.get("/v1/device/staff")
    suspend fun login(staffId: String, pin: String): StaffLoginRes = cloud.post("/v1/device/login", StaffLoginReq(staffId, pin))
    suspend fun logout() = cloud.postEmpty("/v1/device/logout")
    suspend fun approvers(perm: String): List<StaffBrief> = cloud.get("/v1/device/approvers?perm=${enc(perm)}")
    suspend fun approve(approverId: String, pin: String, perm: String): ApproveRes = cloud.post("/v1/device/approve", ApproveReq(approverId, pin, perm))

    // ---------------------------------------------------------------- counter's offline copy and uploads
    /** Null when the counter's copy [have] is still current. */
    suspend fun pack(have: String?): CounterPack? {
        val text = cloud.call(HttpMethod.Get, "/v1/device/pack" + (have?.let { "?have=${enc(it)}" } ?: ""), null)
        val o = wireJson.parseToJsonElement(text).jsonObject
        return if (o["same"] != null) null else wireJson.decodeFromJsonElement(CounterPack.serializer(), o)
    }
    suspend fun running(): List<OrderDto> = cloud.get("/v1/device/running", ListSerializer(OrderDto.serializer()))
    suspend fun uploadOffline(r: OfflineUploadReq): OfflineUploadRes = cloud.post("/v1/device/offline-bills", r)

    // ---------------------------------------------------------------- menu, floor, orders
    suspend fun menu(): SellMenu = cloud.get("/v1/pos/menu")
    suspend fun floor(): Floor = cloud.get("/v1/pos/floor")
    suspend fun order(id: UUID): OrderDto = cloud.get("/v1/pos/orders/$id")
    suspend fun submit(r: SubmitReq): SubmitRes = cloud.post("/v1/pos/orders/submit", r)
    suspend fun requestBill(orderId: UUID) = cloud.postEmpty("/v1/pos/orders/$orderId/request-bill")
    suspend fun info(orderId: UUID, r: InfoReq) = cloud.postOk("/v1/pos/orders/$orderId/info", r)
    suspend fun cancelOrder(orderId: UUID, r: ReasonReq) = cloud.postOk("/v1/pos/orders/$orderId/cancel", r)
    suspend fun move(orderId: UUID, r: MoveReq) = cloud.postOk("/v1/pos/orders/$orderId/move", r)
    suspend fun cancelItem(itemId: UUID, r: ReasonReq) = cloud.postOk("/v1/pos/items/$itemId/cancel", r)
    suspend fun cancelKot(kotId: UUID, r: ReasonReq) = cloud.postOk("/v1/pos/kots/$kotId/cancel", r)
    suspend fun reprintKot(kotId: UUID) = cloud.postEmpty("/v1/pos/kots/$kotId/reprint")
    suspend fun setAvailable(itemId: UUID, available: Boolean) = cloud.postOk("/v1/pos/items/$itemId/available", AvailableReq(available))

    // ---------------------------------------------------------------- Zomato / Swiggy
    /** Needs only the device (rings on the PIN screen too). */
    suspend fun onlineWaiting(): OnlineWaiting = cloud.get("/v1/device/online-waiting")
    suspend fun onlineBoard(): OnlineBoard = cloud.get("/v1/pos/online")
    suspend fun onlineAction(aggId: Long, r: AggActionReq): AggActionRes = cloud.post("/v1/pos/online/$aggId/action", r)
    suspend fun onlineStore(r: StoreToggleReq) = cloud.postOk("/v1/pos/online/store", r)

    // ---------------------------------------------------------------- bills
    suspend fun preview(r: PreviewReq): PreviewRes = cloud.post("/v1/pos/bills/preview", r)
    suspend fun createBill(r: CreateBillReq): IdRes = cloud.post("/v1/pos/bills", r)
    suspend fun quickBill(r: QuickBillReq): IdRes = cloud.post("/v1/pos/bills/quick", r)
    suspend fun settle(billId: UUID, r: SettleReq) = cloud.postOk("/v1/pos/bills/$billId/settle", r)
    suspend fun voidBill(billId: UUID, r: VoidReq) = cloud.postOk("/v1/pos/bills/$billId/void", r)
    suspend fun reprintBill(billId: UUID) = cloud.postEmpty("/v1/pos/bills/$billId/reprint")
    suspend fun bills(from: Long, to: Long, status: String? = null, q: String? = null): List<BillBrief> =
        cloud.get("/v1/pos/bills?from=$from&to=$to" + (status?.let { "&status=$it" } ?: "") + (q?.takeIf { it.isNotBlank() }?.let { "&q=${enc(it)}" } ?: ""),
            ListSerializer(BillBrief.serializer()))
    suspend fun bill(id: UUID): BillDto = cloud.get("/v1/pos/bills/$id")

    // ---------------------------------------------------------------- day
    suspend fun day(): DayRes = cloud.get("/v1/pos/day")
    suspend fun openDay(cash: Long) = cloud.postOk("/v1/pos/day/open", DayOpenReq(cash))
    suspend fun closeDay(counted: Long, note: String): DaySummary = cloud.post("/v1/pos/day/close", DayCloseReq(counted, note))
    suspend fun xReport() = cloud.postEmpty("/v1/pos/day/x-report")
    suspend fun dashboard(period: String?): DashboardV2 = cloud.get("/v1/pos/dashboard" + (period?.let { "?period=${enc(it)}" } ?: ""))
    suspend fun report(type: String, from: Long, to: Long): ReportTable = cloud.get("/v1/pos/reports/${enc(type)}?from=$from&to=$to")

    // ---------------------------------------------------------------- customers, expenses
    suspend fun customers(q: String): List<CustomerRow> = cloud.get("/v1/pos/customers?q=${enc(q)}", ListSerializer(CustomerRow.serializer()))
    suspend fun findOrCreateCustomer(r: FindCustomerReq): IdRes = cloud.post("/v1/pos/customers/find-or-create", r)
    suspend fun expenseHeads(): List<ExpenseHeadRow> = cloud.get("/v1/pos/expense-heads", ListSerializer(ExpenseHeadRow.serializer()))
    suspend fun addExpense(r: ExpenseReq): IdRes = cloud.post("/v1/pos/expenses", r)

    // ---------------------------------------------------------------- printing
    suspend fun printProblems(): List<JobStatus> = cloud.get("/v1/pos/print/problems", ListSerializer(JobStatus.serializer()))
    suspend fun retryPrint(jobId: String) = cloud.postEmpty("/v1/pos/print/$jobId/retry")
    suspend fun cancelPrint(jobId: String) = cloud.postEmpty("/v1/pos/print/$jobId/cancel")
    suspend fun claim(): List<StationJob> = wireJson.decodeFromString(ListSerializer(StationJob.serializer()), cloud.call(HttpMethod.Post, "/v1/print/claim", "{}"))
    suspend fun printed(jobId: String, ok: Boolean, error: String = "") = cloud.postOk("/v1/print/$jobId/done", DoneReq(ok, error.take(200)))
}
