package com.tellex.cloud.ai

import com.tellex.cloud.Db
import com.tellex.cloud.PosServices
import com.tellex.cloud.Scope
import com.tellex.cloud.uuid
import com.tellex.pos.cloudproto.DashMath
import com.tellex.pos.cloudproto.ReportCol
import com.tellex.pos.cloudproto.ReportTable
import com.tellex.pos.cloudproto.ReportType
import com.tellex.pos.core.BillLine
import com.tellex.pos.core.ChargeLine
import com.tellex.pos.core.Money
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** An outlet the assistant may read: one the asker can see AND that has the AI add-on. */
class AiOutlet(val id: UUID, val name: String, val zone: ZoneId, val addons: Set<String> = emptySet())

/**
 * Who is asking and what they may see, worked out by the server from the signed-in session (never from the request).
 * [helpOnly] = people without report access: only the help articles. [context] is what their screen shows (short
 * strings from the page), passed to the model as data.
 */
class AiCtx(
    val scope: Scope,
    val businessId: UUID,
    val outlets: List<AiOutlet>,
    val who: String,
    val role: String,
    val helpOnly: Boolean,
    val surface: String,
    val context: Map<String, String> = emptyMap(),
    val now: Long = System.currentTimeMillis(),
) {
    /** Dates the person says ("today", "last week") are in the time zone of their outlets. */
    val zone: ZoneId get() = outlets.firstOrNull()?.zone ?: ZoneId.of("Asia/Kolkata")
    fun withAddon(a: String) = outlets.filter { a in it.addons }
}

/** A tool refusal the model can read and recover from (bad argument, unknown bill, …). */
class ToolError(message: String) : Exception(message)

/**
 * The assistant's read-only tools, on the cloud's own tables. Every query runs in its own short transaction under the
 * asker's row-level-security scope, and is further limited to [AiCtx.outlets]. There are no write tools. Figures come
 * from the same builders as the website's dashboard and reports, so the assistant never disagrees with them. Money
 * leaves here already formatted in rupees; customer phone numbers leave masked to the last four digits.
 */
class AiTools(private val db: Db, private val pos: PosServices, private val help: HelpIndex) {
    private val json = Json { ignoreUnknownKeys = true }

    // ------------------------------------------------------------------ specs

    fun specs(ctx: AiCtx, allowDelegate: Boolean): List<ToolSpec> = buildList {
        add(spec("get_context", "Who is asking, today's date and time, the outlets you may read and what their screen shows. Call first when unsure.", obj()))
        add(spec("search_help", "Search the Tellex POS help articles for how-to questions (website setup, menu, staff, devices, printers and the print helper, day start/close, billing, offline billing, online orders, messages, payouts).",
            obj("query" to str("Words to search for, e.g. 'register kitchen screen'"), required = listOf("query"))))
        add(spec("write_todos", "Show the user a short plan for a multi-step question, and tick steps off as you finish them. Use only for questions needing 3 or more lookups.",
            obj("todos" to arr(obj("text" to str("Step, under 60 characters"), "done" to bool("Finished?"), required = listOf("text", "done")), "The whole list each time"), required = listOf("todos"))))
        if (ctx.helpOnly) return@buildList
        add(spec("sales_summary", "Sales dashboard for a date range: net sales, bills, average bill, discounts, GST, cancellations, voided bills, payment modes, order types, busy hours, top items, comparison with an earlier period, and (when a day is open) running orders and cash expected in the drawer.",
            obj("outlet" to outletArg(), "from" to date("First day"), "to" to date("Last day (inclusive)"), required = listOf("from", "to"))))
        add(spec("analyze", "Flexible totals grouped one way, for questions the summary doesn't answer (e.g. sales by weekday for 3 months, item quantity by day, Swiggy bills by hour, expenses by head, cancellations by staff). Returns at most 200 rows.",
            obj("outlet" to outletArg(), "from" to date("First day"), "to" to date("Last day (inclusive)"),
                "measure" to enumOf(Analyze.MEASURES, "What to total"), "group_by" to enumOf(Analyze.GROUPS, "How to group"),
                "order_type" to enumOf(Analyze.ORDER_TYPES, "Only this order type"), "payment_mode" to enumOf(Analyze.MODES, "Only this payment mode"),
                "item" to str("Only items whose name contains this text"), "sort" to enumOf(listOf("value_desc", "value_asc", "key"), "Row order (default value_desc)"),
                required = listOf("from", "to", "measure", "group_by"))))
        add(spec("report", "One of the restaurant's standard reports for a date range, the same as the website's Reports page (day book, GST, trial balance, creditors, voids, discounts, NC KOTs, audit and more). Returns up to 60 rows.",
            obj("type" to enumOf(ReportType.entries.map { it.name }, "Which report"), "outlet" to outletArg(), "from" to date("First day"), "to" to date("Last day (inclusive)"),
                required = listOf("type", "from", "to"))))
        add(spec("find_bills", "Find bills by date range and text (bill number, customer name or phone, Swiggy/Zomato order id) or status. Returns up to 20.",
            obj("outlet" to outletArg(), "from" to date("First day"), "to" to date("Last day (inclusive)"), "text" to str("Search text"),
                "status" to enumOf(listOf("PAID", "UNPAID", "VOID"), "Bill status"), required = listOf("from", "to"))))
        add(spec("bill_detail", "One bill in full: items, charges, GST, payments, who made it, status and void reason.",
            obj("outlet" to outletArg(), "bill" to str("Bill number or label as printed, e.g. 1234 or 24-25/1234"), required = listOf("bill"))))
        add(spec("menu_lookup", "Menu items as sold at an outlet: prices for dine-in, takeaway, delivery, Swiggy and Zomato (after the outlet's own prices), sizes, category, veg, out of stock and stock count.",
            obj("outlet" to outletArg(), "query" to str("Item name or code (blank = first 30 items)"))))
        add(spec("day_status", "Is the business day open now, since when and who opened it, opening cash, sales so far, cash expected in the drawer, running orders, which devices are online, and bills still waiting to upload from a counter that was offline.",
            obj("outlet" to outletArg())))
        add(spec("kot_status", "Kitchen tickets (KOTs) of the open day: how many are new, being prepared or ready, and the oldest ones still waiting with their table and items. Late = waiting more than 20 minutes.",
            obj("outlet" to outletArg())))
        add(spec("customer_lookup", "Customers by name or the last digits of their phone: dues (credit) outstanding, credit limit, wallet balance, visits and last visit. With no query: the customers who owe the most.",
            obj("outlet" to outletArg(), "query" to str("Name, or at least 4 digits of the phone; blank = top dues"))))
        add(spec("staff_sales", "Sales by staff for a date range: per waiter (the person who took the order) and per cashier (who made the bill), with bills and amounts.",
            obj("outlet" to outletArg(), "from" to date("First day"), "to" to date("Last day (inclusive)"), required = listOf("from", "to"))))
        add(spec("stock_status", "Current stock of items with stock tracking on, with out-of-stock and low-stock flags.", obj("outlet" to outletArg())))
        if (ctx.withAddon(ONLINE).isNotEmpty())
            add(spec("online_orders", "Swiggy / Zomato orders for a date range: how many came, were accepted, rejected or missed, how fast they were accepted, and the missed or rejected ones.",
                obj("outlet" to outletArg(), "from" to date("First day"), "to" to date("Last day (inclusive)"), required = listOf("from", "to"))))
        if (ctx.withAddon(RECON).isNotEmpty())
            add(spec("payout_issues", "Open problems found by the payout check in Swiggy / Zomato payout files: short payments, missing orders, wrong commission, with the amounts.",
                obj("outlet" to outletArg())))
        add(spec("read_scratch", "Read more of a large tool result that was saved aside (you get its id in the result).",
            obj("id" to str("Scratch id, e.g. s1"), "offset" to int("Character offset to start from"), required = listOf("id"))))
        if (allowDelegate) add(spec("delegate", "Hand a self-contained sub-question to a helper that has the same data tools and returns a short written summary. Use for heavy comparisons over many periods so your own context stays small. At most 3 per question.",
            obj("task" to str("The sub-question with every detail it needs: outlet, exact dates, what to compute"), required = listOf("task"))))
    }

    // ------------------------------------------------------------------ execution

    /** Runs one tool. A business rule from the services (e.g. an outlet it cannot see) comes back as a readable [ToolError]. */
    suspend fun run(ctx: AiCtx, call: ToolCall): JsonObject = try { dispatch(ctx, call) } catch (e: com.tellex.pos.core.PosError) { throw ToolError(e.msg.en) }

    private suspend fun dispatch(ctx: AiCtx, call: ToolCall): JsonObject = when (call.name) {
        "get_context" -> context(ctx)
        "search_help" -> searchHelp(call.args.s("query") ?: throw ToolError("query is required"))
        "sales_summary" -> data(ctx) { salesSummary(ctx, call.args) }
        "analyze" -> data(ctx) { Analyze.run(db, ctx, resolve(ctx, call.args), range(call.args), call.args) }
        "report" -> data(ctx) { report(ctx, call.args) }
        "find_bills" -> data(ctx) { findBills(ctx, call.args) }
        "bill_detail" -> data(ctx) { billDetail(ctx, call.args) }
        "menu_lookup" -> data(ctx) { menu(ctx, call.args) }
        "day_status" -> data(ctx) { dayStatus(ctx, call.args) }
        "kot_status" -> data(ctx) { kotStatus(ctx, call.args) }
        "customer_lookup" -> data(ctx) { customers(ctx, call.args) }
        "staff_sales" -> data(ctx) { staffSales(ctx, call.args) }
        "stock_status" -> data(ctx) { table(pos.reports.run(ctx.scope, ReportType.STOCK_CURRENT, resolve(ctx, call.args), ctx.now, ctx.now)) }
        "online_orders" -> data(ctx) { onlineOrders(ctx, call.args) }
        "payout_issues" -> data(ctx) { payoutIssues(ctx, call.args) }
        else -> throw ToolError("Unknown tool ${call.name}.")
    }

    private inline fun data(ctx: AiCtx, block: () -> JsonObject): JsonObject {
        if (ctx.helpOnly) throw ToolError("This person can only get help articles, not sales data.")
        return block()
    }

    /** Human label for the step chips ("Looking up sales…" → "Looked up sales"). */
    fun label(call: ToolCall, done: Boolean, hi: Boolean): String {
        val r = runCatching { range(call.args) }.getOrNull()
        val span = r?.let { (a, b) -> if (a == b) " · " + prettyDay(a, hi) else " · " + prettyDay(a, hi) + " – " + prettyDay(b, hi) }.orEmpty()
        fun l(enRun: String, enDone: String, hiRun: String, hiDone: String) = if (hi) (if (done) hiDone else hiRun) else (if (done) enDone else enRun)
        return when (call.name) {
            "get_context" -> l("Checking your outlets…", "Checked your outlets", "आउटलेट देख रहे हैं…", "आउटलेट देखे")
            "search_help" -> l("Searching help…", "Searched help", "मदद खोज रहे हैं…", "मदद खोजी")
            "sales_summary" -> l("Looking up sales", "Looked up sales", "बिक्री देख रहे हैं", "बिक्री देखी") + span
            "analyze" -> l("Analysing", "Analysed", "विश्लेषण कर रहे हैं", "विश्लेषण किया") + " " + (call.args.s("measure") ?: "").replace('_', ' ') + span
            "report" -> l("Running a report", "Ran a report", "रिपोर्ट बना रहे हैं", "रिपोर्ट बनाई") + span
            "find_bills" -> l("Finding bills", "Found bills", "बिल खोज रहे हैं", "बिल खोजे") + span
            "bill_detail" -> l("Opening bill ", "Opened bill ", "बिल खोल रहे हैं ", "बिल खोला ") + (call.args.s("bill") ?: "").take(20)
            "menu_lookup" -> l("Checking the menu…", "Checked the menu", "मेनू देख रहे हैं…", "मेनू देखा")
            "day_status" -> l("Checking today's status…", "Checked today's status", "आज की स्थिति देख रहे हैं…", "आज की स्थिति देखी")
            "kot_status" -> l("Checking the kitchen…", "Checked the kitchen", "किचन देख रहे हैं…", "किचन देखा")
            "customer_lookup" -> l("Looking up customers…", "Looked up customers", "ग्राहक देख रहे हैं…", "ग्राहक देखे")
            "staff_sales" -> l("Checking staff sales", "Checked staff sales", "स्टाफ़ की बिक्री देख रहे हैं", "स्टाफ़ की बिक्री देखी") + span
            "stock_status" -> l("Checking stock…", "Checked stock", "स्टॉक देख रहे हैं…", "स्टॉक देखा")
            "online_orders" -> l("Checking online orders", "Checked online orders", "ऑनलाइन ऑर्डर देख रहे हैं", "ऑनलाइन ऑर्डर देखे") + span
            "payout_issues" -> l("Checking payouts…", "Checked payouts", "पेआउट देख रहे हैं…", "पेआउट देखे")
            "read_scratch" -> l("Reading details…", "Read details", "विवरण पढ़ रहे हैं…", "विवरण पढ़ा")
            "delegate" -> l("Working on a sub-question…", "Finished a sub-question", "एक हिस्सा देख रहे हैं…", "एक हिस्सा पूरा")
            else -> call.name
        }
    }

    private fun prettyDay(d: LocalDate, hi: Boolean): String = d.format(DateTimeFormatter.ofPattern("d MMM", if (hi) Locale.forLanguageTag("hi-IN") else Locale.ENGLISH))

    // ------------------------------------------------------------------ tools

    private fun context(ctx: AiCtx): JsonObject = buildJsonObject {
        val now = Instant.ofEpochMilli(ctx.now).atZone(ctx.zone)
        put("now", now.format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, h:mm a", Locale.ENGLISH)) + " (" + ctx.zone.id + ")")
        put("today", now.toLocalDate().toString())
        put("asker", ctx.who); put("role", ctx.role); put("using", ctx.surface)
        put("help_only", ctx.helpOnly)
        putJsonArray("outlets") { ctx.outlets.forEach { o -> add(buildJsonObject { put("id", o.id.toString()); put("name", o.name) }) } }
        if (ctx.context.isNotEmpty()) putJsonObject("screen") { ctx.context.forEach { (k, v) -> put(k, v) } }
    }

    private fun searchHelp(q: String): JsonObject {
        val hits = help.search(q.take(200), 3)
        return buildJsonObject {
            if (hits.isEmpty()) put("note", "No help article matched. Answer from general knowledge only if you are sure; otherwise suggest contacting the Account Manager.")
            putJsonArray("articles") { hits.forEach { h -> add(buildJsonObject { put("article", h.article); put("section", h.section); put("text", h.text.take(1500)) }) } }
        }
    }

    private suspend fun salesSummary(ctx: AiCtx, a: JsonObject): JsonObject {
        val ids = resolve(ctx, a); val (from, to) = range(a); val (f, t) = millis(ctx, from, to)
        val d = pos.dashboards.forRange(ctx.scope, ids, f, t, ctx.now)
        return buildJsonObject {
            put("outlets", names(ctx, ids)); put("from", from.toString()); put("to", to.toString())
            put("net_sales", Money.format(d.net)); put("bills", d.bills); put("average_bill", Money.format(d.avg))
            if (d.avgTarget > 0) put("average_bill_target", Money.format(d.avgTarget))
            put("gross_sales_before_discount", Money.format(d.gross))
            put("discount", Money.format(d.discount)); put("discount_pct_of_sales", pct(d.discountPctBps))
            if (d.discountCapBps > 0) put("discount_alert_above_pct", pct(d.discountCapBps))
            put("gst", Money.format(d.tax)); put("sales_without_gst", Money.format(d.netAfterTax)); put("gst_slabs", d.gstSlabLabel)
            put("cancelled_items", d.cancelledItems); put("cancelled_items_value", Money.format(d.cancelledValue))
            put("voided_bills", d.voids); put("voided_bills_value", Money.format(d.voidValue))
            d.compareNet?.let { put("compare_label", d.compareLabel); put("compare_net_sales", Money.format(it)); if (it > 0) put("change_pct", String.format(Locale.ROOT, "%+.1f%%", (d.net - it) * 100.0 / it)) }
            putJsonArray("payment_modes") { d.byMode.forEach { m -> add(buildJsonObject { put("mode", m.label); put("amount", Money.format(m.amount)); put("bills", m.count) }) } }
            putJsonArray("order_types") { d.channelMix.forEach { m -> add(buildJsonObject { put("type", m.label); put("amount", Money.format(m.amount)); put("bills", m.count) }) } }
            putJsonArray("busy_hours") { d.hourly.filter { it.bills > 0 }.forEach { h -> add(buildJsonObject { put("hour", hour(h.hour)); put("sales", Money.format(h.sales)); put("bills", h.bills); if (h.peak) put("peak", true) }) } }
            putJsonArray("top_items_by_qty") { d.topItems.forEach { i -> add(buildJsonObject { put("item", i.name); put("qty", i.qty); put("value_before_discount", Money.format(i.amount)) }) } }
            if (d.cancelLog.isNotEmpty()) putJsonArray("recent_cancellations") { d.cancelLog.take(15).forEach { c -> add(buildJsonObject { put("at", time(ctx, c.at)); put("item", c.item); put("qty", c.qty); put("value", Money.format(c.value)); put("reason", c.reason); put("by", c.by); put("where", c.table) }) } }
            if (d.dayOpen) {
                put("running_orders_now", d.runningOrders); put("running_value_now", Money.format(d.runningValue))
                if (d.tablesTotal > 0) put("tables_busy_now", "${d.tablesBusy} of ${d.tablesTotal}")
            }
            if (d.cashKnown) putJsonObject("cash_drawer_now") {
                put("opening_cash", Money.format(d.openingCash)); put("cash_sales", Money.format(d.cashSales)); put("cash_expenses", Money.format(d.cashOut))
                if (d.otherCash != 0L) put("other_cash_in_out", Money.format(d.otherCash))
                put("expected_cash", Money.format(d.expectedCash))
            }
        }
    }

    private suspend fun report(ctx: AiCtx, a: JsonObject): JsonObject {
        val type = a.s("type")?.let { t -> ReportType.entries.firstOrNull { it.name == t } } ?: throw ToolError("type must be one of ${ReportType.entries.joinToString { it.name }}")
        val ids = resolve(ctx, a); val (from, to) = range(a); val (f, t) = millis(ctx, from, to)
        return table(pos.reports.run(ctx.scope, type, ids, f, t))
    }

    /** A report as rows of {column: value}; money in rupees. Long reports are cut (the model is told). */
    private fun table(t: ReportTable, max: Int = 60): JsonObject = buildJsonObject {
        put("report", t.title)
        fun cell(c: ReportCol, v: String): String = if (c.type == ReportCol.MONEY && v.isNotEmpty() && v != "-") "₹$v" else v
        putJsonArray("rows") {
            t.rows.take(max).forEach { r -> add(buildJsonObject { t.cols.forEachIndexed { i, c -> put(c.title, cell(c, r.getOrElse(i) { "" })) } }) }
        }
        t.totals?.takeIf { it.isNotEmpty() }?.let { tot -> putJsonObject("totals") { t.cols.forEachIndexed { i, c -> tot.getOrNull(i)?.takeIf { it.isNotEmpty() }?.let { put(c.title, cell(c, it)) } } } }
        if (t.rows.size > max || t.truncated) put("more", "Only the first ${minOf(max, t.rows.size)} rows are shown; the full report is on the website (Sales → Reports).")
        if (t.rows.isEmpty()) put("note", "Nothing in these dates.")
        if (t.note.isNotEmpty()) put("about", t.note)
    }

    private suspend fun findBills(ctx: AiCtx, a: JsonObject): JsonObject {
        val ids = resolve(ctx, a); val (from, to) = range(a); val (f, t) = millis(ctx, from, to)
        val text = a.s("text")?.trim()?.take(40).orEmpty()
        val digits = text.filter(Char::isDigit)
        val status = a.s("status")?.takeIf { it in setOf("PAID", "UNPAID", "VOID") }
        class Row(val outlet: String, val label: String, val at: Long, val type: String, val table: String, val customer: String, val phone: String, val ref: String, val total: Long, val status: String)
        val rows = db.tx(ctx.scope) {
            query("""SELECT o.name, b.bill_label, b.created_at, b.order_type, b.table_label, b.customer_name, b.customer_phone, b.platform_ref, b.total, b.status
                     FROM bills b JOIN outlets o ON o.id = b.outlet_id
                     WHERE b.outlet_id = ANY(?::uuid[]) AND b.created_at BETWEEN ? AND ?
                       AND (?::text IS NULL OR b.status = ?::text)
                       AND (? = '' OR b.bill_label ILIKE '%' || ? || '%' OR b.bill_no::text = ? OR b.customer_name ILIKE '%' || ? || '%'
                            OR (length(?) >= 4 AND b.customer_phone LIKE '%' || ?) OR b.platform_ref ILIKE '%' || ? || '%')
                     ORDER BY b.created_at DESC LIMIT 21""",
                arr(ids), Instant.ofEpochMilli(f), Instant.ofEpochMilli(t), status, status, text, text, text, text, digits, digits, text) {
                Row(it.getString(1), it.getString(2), it.getTimestamp(3).time, it.getString(4), it.getString(5), it.getString(6), it.getString(7), it.getString(8), it.getLong(9), it.getString(10))
            }
        }
        return buildJsonObject {
            put("count_shown", rows.size.coerceAtMost(20)); if (rows.size > 20) put("more", "Only the newest 20 are shown; narrow the search.")
            putJsonArray("bills") {
                rows.take(20).forEach { b ->
                    add(buildJsonObject {
                        if (ids.size > 1) put("outlet", b.outlet)
                        put("bill", b.label); put("at", time(ctx, b.at)); put("type", DashMath.typeLabel(b.type))
                        if (b.table.isNotBlank()) put("table", b.table)
                        if (b.customer.isNotBlank()) put("customer", b.customer)
                        if (b.phone.isNotBlank()) put("phone", maskPhone(b.phone))
                        if (b.ref.isNotBlank()) put("platform_order", b.ref)
                        put("total", Money.format(b.total)); put("status", b.status)
                    })
                }
            }
        }
    }

    private suspend fun billDetail(ctx: AiCtx, a: JsonObject): JsonObject {
        val ids = resolve(ctx, a)
        val q = a.s("bill")?.trim()?.take(40)?.takeIf { it.isNotEmpty() } ?: throw ToolError("bill is required")
        val no = q.substringAfterLast('/').trim().toLongOrNull()
        val found = db.tx(ctx.scope) {
            val b = one("""SELECT b.id, o.name AS outlet, b.bill_label, b.created_at, b.order_type, b.table_label, b.customer_name, b.customer_phone, b.items, b.charge_lines,
                                  b.items_gross, b.discount, b.discount_reason, b.charges, b.cgst + b.sgst + b.igst AS gst, b.round_off, b.total, b.nc_value, b.status,
                                  b.void_reason, b.void_at, b.platform_ref, b.offline, COALESCE(s.name, '') AS by_name, COALESCE(v.name, '') AS void_name
                           FROM bills b JOIN outlets o ON o.id = b.outlet_id LEFT JOIN staff s ON s.id = b.created_by LEFT JOIN staff v ON v.id = b.void_by
                           WHERE b.outlet_id = ANY(?::uuid[]) AND (b.bill_label = ? OR (?::bigint IS NOT NULL AND b.bill_no = ?::bigint))
                           ORDER BY (b.bill_label = ?) DESC, b.created_at DESC LIMIT 1""", arr(ids), q, no, no, q) { r ->
                buildJsonObject {
                    if (ids.size > 1) put("outlet", r.getString("outlet"))
                    put("bill", r.getString("bill_label")); put("at", time(ctx, r.getTimestamp("created_at").time)); put("type", DashMath.typeLabel(r.getString("order_type")))
                    r.getString("table_label").takeIf { it.isNotBlank() }?.let { put("table", it) }
                    r.getString("customer_name").takeIf { it.isNotBlank() }?.let { put("customer", it) }
                    r.getString("customer_phone").takeIf { it.isNotBlank() }?.let { put("phone", maskPhone(it)) }
                    r.getString("platform_ref").takeIf { it.isNotBlank() }?.let { put("platform_order", it) }
                    val lines = runCatching { json.decodeFromString(ListSerializer(BillLine.serializer()), r.getString("items")) }.getOrDefault(emptyList())
                    putJsonArray("items") {
                        lines.forEach { i -> add(buildJsonObject { put("item", i.name); put("qty", i.qty); put("rate", Money.format(i.rate)); put("amount", Money.format(i.amount))
                            if (i.detail.isNotBlank()) put("detail", i.detail); if (i.isNc) put("no_charge", true) }) }
                    }
                    val charges = runCatching { json.decodeFromString(ListSerializer(ChargeLine.serializer()), r.getString("charge_lines")) }.getOrDefault(emptyList())
                    if (charges.isNotEmpty()) putJsonArray("charges") { charges.forEach { c -> add(buildJsonObject { put("label", c.label); put("amount", Money.format(c.amount)) }) } }
                    put("items_total", Money.format(r.getLong("items_gross"))); put("discount", Money.format(r.getLong("discount")))
                    r.getString("discount_reason").takeIf { it.isNotBlank() }?.let { put("discount_reason", it) }
                    if (r.getLong("nc_value") > 0) put("free_nc_value", Money.format(r.getLong("nc_value")))
                    put("gst", Money.format(r.getLong("gst"))); put("round_off", Money.format(r.getLong("round_off"))); put("total", Money.format(r.getLong("total")))
                    put("status", r.getString("status")); put("made_by", r.getString("by_name"))
                    if (r.getBoolean("offline")) put("made_offline", true)
                    if (r.getString("status") == "VOID") {
                        put("void_reason", r.getString("void_reason")); put("voided_by", r.getString("void_name"))
                        r.getTimestamp("void_at")?.let { put("voided_at", time(ctx, it.time)) }
                    }
                } to r.uuid("id")!!
            } ?: return@tx null
            val pays = query("SELECT p.mode, p.amount, p.created_at, p.reference FROM payments p WHERE p.bill_id = ? ORDER BY p.created_at", b.second) {
                buildJsonObject { put("mode", it.getString(1)); put("amount", Money.format(it.getLong(2))); put("at", time(ctx, it.getTimestamp(3).time))
                    it.getString(4).takeIf { s -> s.isNotBlank() }?.let { s -> put("reference", s.take(30)) } }
            }
            JsonObject(b.first + ("payments" to kotlinx.serialization.json.JsonArray(pays)))
        }
        return found ?: throw ToolError("No bill '$q' found. Try find_bills with a date range.")
    }

    private suspend fun menu(ctx: AiCtx, a: JsonObject): JsonObject {
        val ids = resolve(ctx, a).take(5)
        val q = a.s("query")?.trim()?.take(40).orEmpty()
        val types = listOf("DINE_IN" to "dine_in", "TAKEAWAY" to "takeaway", "DELIVERY" to "delivery", "SWIGGY" to "swiggy", "ZOMATO" to "zomato")
        val menus = ids.map { it to pos.screens.sellMenu(ctx.scope, it, ctx.businessId) }
        return buildJsonObject {
            putJsonArray("outlets") {
                for ((id, m) in menus) {
                    val cats = m.categories.associate { it.id to it.name }
                    val hits = m.items.filter { q.isEmpty() || it.name.contains(q, true) || it.nameHi.contains(q) || it.code.equals(q, true) }
                    add(buildJsonObject {
                        put("outlet", names(ctx, listOf(id)))
                        if (hits.size > 30) put("more", "Only 30 shown; search by name.")
                        if (hits.isEmpty()) put("note", "No item matches '$q' at this outlet (it may be hidden here, switched off, or spelt differently).")
                        putJsonArray("items") {
                            hits.take(30).forEach { i ->
                                add(buildJsonObject {
                                    put("item", i.name); put("code", i.code); put("category", cats[i.categoryId].orEmpty()); put("veg", i.isVeg)
                                    if (!i.available) put("out_of_stock", true)
                                    val sizes = m.variants.filter { it.itemId == i.id }
                                    if (sizes.isEmpty()) putJsonObject("price") { types.forEach { (t, n) -> put(n, Money.format(i.prices.toPriceSet().forType(t))) } }
                                    else putJsonArray("sizes") { sizes.forEach { v -> add(buildJsonObject { put("size", v.name); if (!v.available) put("out_of_stock", true)
                                        putJsonObject("price") { types.forEach { (t, n) -> put(n, Money.format(v.prices.toPriceSet().forType(t))) } } }) } }
                                    i.taxBps?.let { put("gst", pct(it)) }
                                    if (i.trackStock) put("stock", i.stockQty)
                                })
                            }
                        }
                    })
                }
            }
            put("about", "Prices before GST, after this outlet's own prices. A blank takeaway/delivery/Swiggy/Zomato price on the website falls back to the dine-in price.")
        }
    }

    private suspend fun dayStatus(ctx: AiCtx, a: JsonObject): JsonObject {
        val ids = resolve(ctx, a)
        class Dev(val kind: String, val online: Int, val total: Int, val pending: Int)
        class Open(val at: Long, val cash: Long, val by: String)
        class One(val id: UUID, val open: Open?, val devs: List<Dev>, val dash: com.tellex.pos.cloudproto.DashboardV2?)
        val all = ids.map { id ->
            val (open, devs) = db.tx(ctx.scope) {
                one("""SELECT w.opened_at, w.opening_cash, COALESCE(s.name, '') FROM work_periods w LEFT JOIN staff s ON s.id = w.opened_by
                       WHERE w.outlet_id = ? AND w.closed_at IS NULL""", id) { Open(it.getTimestamp(1).time, it.getLong(2), it.getString(3)) } to
                    query("""SELECT kind, COUNT(*) FILTER (WHERE last_seen > now() - interval '2 minutes'), COUNT(*), COALESCE(SUM(pending_offline), 0)
                             FROM devices WHERE outlet_id = ? AND revoked_at IS NULL AND kind <> 'MAIN' GROUP BY kind ORDER BY kind""", id) {
                        Dev(it.getString(1), it.getInt(2), it.getInt(3), it.getInt(4))
                    }
            }
            One(id, open, devs, open?.let { pos.dashboards.forDay(ctx.scope, id, null, ctx.now) })
        }
        return buildJsonObject {
            putJsonArray("outlets") {
                for (o in all) add(buildJsonObject {
                    put("outlet", names(ctx, listOf(o.id)))
                    val open = o.open; val d = o.dash
                    if (open == null || d == null) put("day_open", false)
                    else {
                        put("day_open", true); put("opened_at", time(ctx, open.at)); put("opened_by", open.by); put("opening_cash", Money.format(open.cash))
                        put("net_sales_so_far", Money.format(d.net)); put("bills_so_far", d.bills)
                        put("cash_sales", Money.format(d.cashSales)); put("cash_expenses", Money.format(d.cashOut)); put("expected_cash_in_drawer", Money.format(d.expectedCash))
                        put("running_orders", d.runningOrders); put("running_value", Money.format(d.runningValue))
                    }
                    putJsonArray("devices") { o.devs.forEach { v -> add(buildJsonObject { put("kind", v.kind.lowercase().replace('_', ' ')); put("online_now", v.online); put("registered", v.total) }) } }
                    o.devs.sumOf { it.pending }.takeIf { it > 0 }?.let { put("offline_bills_waiting_to_upload", it) }
                })
            }
            put("about", "A device counts as online if it talked to the cloud in the last 2 minutes.")
        }
    }

    private suspend fun kotStatus(ctx: AiCtx, a: JsonObject): JsonObject {
        val ids = resolve(ctx, a)
        class K(val outlet: String, val no: Long, val kitchen: String, val where: String, val status: String, val at: Long, val items: String)
        val (counts, waiting) = db.tx(ctx.scope) {
            val open = "k.outlet_id = ANY(?::uuid[]) AND k.work_period_id IN (SELECT id FROM work_periods WHERE outlet_id = ANY(?::uuid[]) AND closed_at IS NULL)"
            val counts = query("""SELECT k.status, k.kitchen_status, COUNT(*), COUNT(*) FILTER (WHERE k.created_at < now() - interval '20 minutes') FROM kots k
                                  WHERE $open GROUP BY 1, 2""", arr(ids), arr(ids)) { listOf(it.getString(1), it.getString(2), it.getInt(3).toString(), it.getInt(4).toString()) }
            val waiting = query("""SELECT o.name AS outlet, k.kot_no, COALESCE(kt.name, '') AS kitchen, COALESCE(t.name, '') AS tbl, od.type, k.kitchen_status, k.created_at,
                                          (SELECT string_agg(i.qty || '× ' || i.name || CASE WHEN i.variant_name <> '' THEN ' (' || i.variant_name || ')' ELSE '' END, ', ' ORDER BY i.line_seq)
                                           FROM order_items i WHERE i.kot_id = k.id AND i.status = 'ACTIVE') AS items
                                   FROM kots k JOIN outlets o ON o.id = k.outlet_id JOIN orders od ON od.id = k.order_id
                                   LEFT JOIN kitchens kt ON kt.id = k.kitchen_id LEFT JOIN dining_tables t ON t.id = od.table_id
                                   WHERE $open AND k.status = 'ACTIVE' AND k.kitchen_status IN ('NEW', 'PREPARING', 'READY')
                                   ORDER BY k.created_at LIMIT 15""", arr(ids), arr(ids)) {
                K(it.getString("outlet"), it.getLong("kot_no"), it.getString("kitchen"), it.getString("tbl").ifBlank { DashMath.typeLabel(it.getString("type")) },
                    it.getString("kitchen_status"), it.getTimestamp("created_at").time, it.getString("items").orEmpty())
            }
            counts to waiting
        }
        val active = counts.filter { it[0] == "ACTIVE" }
        fun n(st: String) = active.filter { it[1] == st }.sumOf { it[2].toInt() }
        return buildJsonObject {
            if (counts.isEmpty() && waiting.isEmpty()) { put("note", "No kitchen tickets: either no day is open or nothing has been sent to the kitchen yet."); return@buildJsonObject }
            put("new", n("NEW")); put("preparing", n("PREPARING")); put("ready_to_serve", n("READY")); put("served", n("SERVED"))
            put("late_over_20_min", active.filter { it[1] == "NEW" || it[1] == "PREPARING" }.sumOf { it[3].toInt() })
            counts.filter { it[0] == "CANCELLED" }.sumOf { it[2].toInt() }.takeIf { it > 0 }?.let { put("cancelled_today", it) }
            putJsonArray("oldest_waiting") {
                waiting.forEach { k -> add(buildJsonObject {
                    if (ids.size > 1) put("outlet", k.outlet)
                    put("kot", k.no); if (k.kitchen.isNotEmpty()) put("kitchen", k.kitchen); put("for", k.where); put("status", k.status.lowercase())
                    put("waiting_minutes", ((ctx.now - k.at) / 60_000).coerceAtLeast(0)); put("items", k.items.take(200))
                }) }
            }
        }
    }

    private suspend fun customers(ctx: AiCtx, a: JsonObject): JsonObject {
        val ids = resolve(ctx, a)
        val q = a.s("query")?.trim()?.take(40).orEmpty()
        val digits = q.filter(Char::isDigit)
        if (q.isNotEmpty() && digits.isNotEmpty() && digits.length < 4 && q.none(Char::isLetter)) throw ToolError("Give at least 4 digits of the phone number.")
        val byName = q.isNotEmpty() && q.any(Char::isLetter)
        class C(val name: String, val phone: String, val outstanding: Long, val limit: Long, val credit: Boolean, val wallet: Long, val visits: Int, val last: Long?, val spent: Long)
        val rows = db.tx(ctx.scope) {
            query("""SELECT c.name, c.phone, COALESCE(SUM(a.outstanding), 0) AS outstanding, COALESCE(MAX(a.credit_limit), 0) AS lim, COALESCE(bool_or(a.is_credit), false) AS credit,
                            COALESCE(SUM(a.wallet_balance), 0) AS wallet, v.visits, v.last, v.spent
                     FROM customers c
                     LEFT JOIN customer_accounts a ON a.customer_id = c.id AND a.outlet_id = ANY(?::uuid[])
                     LEFT JOIN LATERAL (SELECT COUNT(*) AS visits, MAX(b.created_at) AS last, COALESCE(SUM(b.total), 0) AS spent FROM bills b
                                        WHERE b.customer_id = c.id AND b.outlet_id = ANY(?::uuid[]) AND b.status = 'PAID') v ON true
                     WHERE c.business_id = ? AND c.active
                       AND (? = '' OR (? AND c.name ILIKE '%' || ? || '%') OR (NOT ? AND c.phone LIKE '%' || ?))
                     GROUP BY c.id, c.name, c.phone, v.visits, v.last, v.spent
                     HAVING ? <> '' OR COALESCE(SUM(a.outstanding), 0) > 0
                     ORDER BY outstanding DESC, v.last DESC NULLS LAST LIMIT 16""",
                arr(ids), arr(ids), ctx.businessId, q, byName, q, byName, digits, q) {
                C(it.getString(1), it.getString(2), it.getLong(3), it.getLong(4), it.getBoolean(5), it.getLong(6), it.getInt(7), it.getTimestamp(8)?.time, it.getLong(9))
            }
        }
        return buildJsonObject {
            if (rows.isEmpty()) put("note", if (q.isEmpty()) "No customer owes anything." else "No customer matches '$q'.")
            if (rows.size > 15) put("more", "Only 15 shown; search by name or phone.")
            putJsonArray("customers") {
                rows.take(15).forEach { c -> add(buildJsonObject {
                    put("name", c.name); put("phone", maskPhone(c.phone))
                    if (c.credit || c.outstanding != 0L) { put("dues_outstanding", Money.format(c.outstanding)); put("credit_limit", if (c.limit > 0) Money.format(c.limit) else "no limit") }
                    if (c.wallet > 0) put("wallet_balance", Money.format(c.wallet))
                    put("paid_bills", c.visits); put("paid_bills_total", Money.format(c.spent)); c.last?.let { put("last_bill", time(ctx, it)) }
                }) }
            }
        }
    }

    private suspend fun staffSales(ctx: AiCtx, a: JsonObject): JsonObject {
        val ids = resolve(ctx, a); val (from, to) = range(a); val (f, t) = millis(ctx, from, to)
        val waiters = pos.reports.run(ctx.scope, ReportType.WAITER_SALES, ids, f, t)
        val cashiers = db.tx(ctx.scope) {
            query("""SELECT COALESCE(s.name, '-'), COUNT(*), SUM(b.total), COUNT(*) FILTER (WHERE b.discount > 0), COALESCE(SUM(b.discount), 0) FROM bills b
                     LEFT JOIN staff s ON s.id = b.created_by
                     WHERE b.outlet_id = ANY(?::uuid[]) AND b.created_at BETWEEN ? AND ? AND b.status = 'PAID' GROUP BY 1 ORDER BY 3 DESC""",
                arr(ids), Instant.ofEpochMilli(f), Instant.ofEpochMilli(t)) {
                buildJsonObject { put("cashier", it.getString(1)); put("bills", it.getInt(2)); put("amount", Money.format(it.getLong(3)))
                    if (it.getInt(4) > 0) { put("bills_with_discount", it.getInt(4)); put("discount_given", Money.format(it.getLong(5))) } }
            }
        }
        return buildJsonObject {
            put("from", from.toString()); put("to", to.toString())
            put("by_waiter", table(waiters, 30))
            putJsonArray("by_cashier") { cashiers.forEach { add(it) } }
        }
    }

    private suspend fun onlineOrders(ctx: AiCtx, a: JsonObject): JsonObject {
        val all = resolve(ctx, a)
        val ids = all.filter { id -> ctx.outlets.first { it.id == id }.addons.contains(ONLINE) }
        if (ids.isEmpty()) throw ToolError("Online orders is an add-on that is not on for ${names(ctx, all)}.")
        val (from, to) = range(a); val (f, t) = millis(ctx, from, to)
        val (rows, missed) = db.tx(ctx.scope) {
            val rows = query("""SELECT g.platform, g.state, COUNT(*), AVG(extract(epoch FROM g.acted_at - g.received_at)) FILTER (WHERE g.acted_at IS NOT NULL AND g.state NOT IN ('REJECTED', 'TIMED_OUT')),
                                       COALESCE(SUM(b.total) FILTER (WHERE b.status = 'PAID'), 0)
                                FROM agg_orders g LEFT JOIN orders o ON o.agg_order_id = g.id LEFT JOIN bills b ON b.id = o.bill_id
                                WHERE g.outlet_id = ANY(?::uuid[]) AND g.received_at BETWEEN ? AND ? GROUP BY 1, 2 ORDER BY 1, 2""",
                arr(ids), Instant.ofEpochMilli(f), Instant.ofEpochMilli(t)) { listOf(it.getString(1), it.getString(2), it.getInt(3).toString(), (it.getObject(4) as Number?)?.toDouble()?.toString().orEmpty(), it.getLong(5).toString()) }
            val missed = query("""SELECT g.platform, g.external_id, g.state, g.received_at, g.acted_by FROM agg_orders g
                                  WHERE g.outlet_id = ANY(?::uuid[]) AND g.received_at BETWEEN ? AND ? AND g.state IN ('REJECTED', 'TIMED_OUT', 'CANCELLED')
                                  ORDER BY g.received_at DESC LIMIT 15""", arr(ids), Instant.ofEpochMilli(f), Instant.ofEpochMilli(t)) {
                buildJsonObject { put("platform", it.getString(1)); put("order", it.getString(2)); put("state", it.getString(3).lowercase().replace('_', ' '))
                    put("at", time(ctx, it.getTimestamp(4).time)); it.getString(5).takeIf { s -> s.isNotBlank() }?.let { s -> put("by", s) } }
            }
            rows to missed
        }
        return buildJsonObject {
            put("outlets", names(ctx, ids)); put("from", from.toString()); put("to", to.toString())
            if (rows.isEmpty()) put("note", "No online orders in these dates.")
            putJsonArray("by_platform") {
                rows.groupBy { it[0] }.forEach { (p, rs) ->
                    add(buildJsonObject {
                        put("platform", p); put("orders", rs.sumOf { it[2].toInt() })
                        putJsonObject("by_state") { rs.forEach { put(it[1].lowercase().replace('_', ' '), it[2].toInt()) } }
                        val secs = rs.mapNotNull { r -> r[3].toDoubleOrNull()?.let { it * r[2].toInt() to r[2].toInt() } }
                        if (secs.isNotEmpty()) put("avg_seconds_to_accept", (secs.sumOf { it.first } / secs.sumOf { it.second }).toLong())
                        put("paid_bills_value", Money.format(rs.sumOf { it[4].toLong() }))
                    })
                }
            }
            if (missed.isNotEmpty()) putJsonArray("rejected_or_missed") { missed.forEach { add(it) } }
        }
    }

    private suspend fun payoutIssues(ctx: AiCtx, a: JsonObject): JsonObject {
        val all = resolve(ctx, a)
        val ids = all.filter { id -> ctx.outlets.first { it.id == id }.addons.contains(RECON) }
        if (ids.isEmpty()) throw ToolError("The payout check is an add-on that is not on for ${names(ctx, all)}.")
        val (sum, list) = db.tx(ctx.scope) {
            val sum = query("""SELECT i.category, COUNT(*), COALESCE(SUM(i.expected - i.actual), 0) FROM recon_issues i
                               WHERE i.outlet_id = ANY(?::uuid[]) AND i.status IN ('OPEN', 'RAISED') GROUP BY 1 ORDER BY 3 DESC""", arr(ids)) {
                buildJsonObject { put("problem", it.getString(1).lowercase().replace('_', ' ')); put("count", it.getInt(2)); put("short_by", Money.format(it.getLong(3))) }
            }
            val list = query("""SELECT i.category, i.order_ref, i.bill_label, i.expected, i.actual, i.status, i.details, f.platform, f.uploaded_at FROM recon_issues i
                                JOIN payout_files f ON f.id = i.file_id
                                WHERE i.outlet_id = ANY(?::uuid[]) AND i.status IN ('OPEN', 'RAISED') ORDER BY abs(i.expected - i.actual) DESC LIMIT 15""", arr(ids)) {
                buildJsonObject { put("problem", it.getString(1).lowercase().replace('_', ' ')); put("platform", it.getString(8))
                    it.getString(2).takeIf { s -> s.isNotBlank() }?.let { s -> put("order", s) }; it.getString(3).takeIf { s -> s.isNotBlank() }?.let { s -> put("bill", s) }
                    put("expected", Money.format(it.getLong(4))); put("received", Money.format(it.getLong(5))); put("status", it.getString(6).lowercase())
                    it.getString(7).takeIf { s -> s.isNotBlank() }?.let { s -> put("details", s.take(160)) }; put("file_uploaded", time(ctx, it.getTimestamp(9).time)) }
            }
            sum to list
        }
        return buildJsonObject {
            put("outlets", names(ctx, ids))
            if (sum.isEmpty()) put("note", "No open payout problems.")
            putJsonArray("summary") { sum.forEach { add(it) } }
            if (list.isNotEmpty()) putJsonArray("largest") { list.forEach { add(it) } }
        }
    }

    // ------------------------------------------------------------------ arguments

    /** The outlets a call covers: the named one (id or name), or all the asker may read. */
    internal fun resolve(ctx: AiCtx, a: JsonObject): List<UUID> {
        if (ctx.outlets.isEmpty()) throw ToolError("No outlet with the AI Assistant is available.")
        val want = a.s("outlet")?.trim().orEmpty()
        if (want.isEmpty() || want.equals("all", true)) return ctx.outlets.map { it.id }
        ctx.outlets.firstOrNull { it.id.toString() == want }?.let { return listOf(it.id) }
        val byName = ctx.outlets.filter { it.name.contains(want, ignoreCase = true) }
        return when (byName.size) {
            1 -> listOf(byName[0].id)
            0 -> throw ToolError("No outlet '$want'. Outlets you may read: " + ctx.outlets.joinToString { it.name })
            else -> throw ToolError("'$want' matches several outlets: " + byName.joinToString { it.name } + ". Use the id from get_context.")
        }
    }

    internal fun range(a: JsonObject): Pair<LocalDate, LocalDate> {
        fun d(k: String) = a.s(k)?.trim()?.let { runCatching { LocalDate.parse(it) }.getOrNull() ?: throw ToolError("$k must be YYYY-MM-DD") } ?: throw ToolError("$k is required (YYYY-MM-DD)")
        val from = d("from"); val to = d("to")
        if (to < from) throw ToolError("to is before from")
        if (from.plusDays(400) < to) throw ToolError("Ranges are limited to 400 days.")
        return from to to
    }

    private fun names(ctx: AiCtx, ids: List<UUID>) = ctx.outlets.filter { it.id in ids }.joinToString(" + ") { it.name }
    private fun time(ctx: AiCtx, ms: Long): String = Instant.ofEpochMilli(ms).atZone(ctx.zone).format(DateTimeFormatter.ofPattern("d MMM yyyy, h:mm a", Locale.ENGLISH))
    private fun hour(h: Int) = (if (h % 12 == 0) 12 else h % 12).toString() + (if (h < 12) " AM" else " PM")
    private fun pct(bps: Int) = String.format(Locale.ROOT, "%.1f%%", bps / 100.0)

    companion object {
        const val ONLINE = "ONLINE"
        const val RECON = "RECON"

        /** A day range in the asker's time zone, as epoch millis; never past [AiCtx.now]. */
        internal fun millis(ctx: AiCtx, from: LocalDate, to: LocalDate): Pair<Long, Long> =
            from.atStartOfDay(ctx.zone).toInstant().toEpochMilli() to minOf(to.plusDays(1).atStartOfDay(ctx.zone).toInstant().toEpochMilli() - 1, ctx.now)

        internal fun arr(ids: List<UUID>) = ids.joinToString(",", "{", "}")

        /** Last four digits only: customer numbers never reach the model. */
        fun maskPhone(p: String): String { val d = p.filter(Char::isDigit); return if (d.length >= 4) "xxxxxx" + d.takeLast(4) else "xxxx" }

        internal fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
        internal fun JsonObject.i(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull

        // schema helpers (OpenAPI subset Gemini accepts)
        fun obj(vararg props: Pair<String, JsonElement>, required: List<String> = emptyList()): JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") { props.forEach { (k, v) -> put(k, v) } }
            if (required.isNotEmpty()) putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
        }
        fun str(desc: String) = buildJsonObject { put("type", "string"); put("description", desc) }
        fun int(desc: String) = buildJsonObject { put("type", "integer"); put("description", desc) }
        fun bool(desc: String) = buildJsonObject { put("type", "boolean"); put("description", desc) }
        fun date(desc: String) = buildJsonObject { put("type", "string"); put("description", "$desc, YYYY-MM-DD (the outlet's local date)") }
        fun enumOf(values: Collection<String>, desc: String) = buildJsonObject { put("type", "string"); put("description", desc); putJsonArray("enum") { values.forEach { add(JsonPrimitive(it)) } } }
        fun arr(items: JsonObject, desc: String) = buildJsonObject { put("type", "array"); put("description", desc); put("items", items) }
        fun outletArg() = str("Outlet id or name from get_context; leave out for all your outlets")
        fun spec(name: String, desc: String, params: JsonObject) = ToolSpec(name, desc, params)
    }
}
