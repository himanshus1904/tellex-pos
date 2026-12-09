package com.tellex.cloud.ai

import com.tellex.cloud.Db
import com.tellex.cloud.Reports
import com.tellex.cloud.Scope
import com.tellex.cloud.Tx
import com.tellex.pos.cloudproto.DashMath
import com.tellex.pos.core.Money
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/** An outlet the assistant may read: one the asker can see AND that has the AI add-on. */
class AiOutlet(val id: UUID, val name: String)

/**
 * Who is asking and what they may see. [helpOnly] = staff without report access on a tablet: only the help articles.
 * [context] is what their screen shows (short strings from the page), passed to the model as data.
 */
class AiCtx(
    val scope: Scope,
    val outlets: List<AiOutlet>,
    val who: String,
    val role: String,
    val helpOnly: Boolean,
    val surface: String,
    val context: Map<String, String> = emptyMap(),
    val now: Long = System.currentTimeMillis(),
)

/** A tool refusal the model can read and recover from (bad argument, unknown bill, …). */
class ToolError(message: String) : Exception(message)

/**
 * The assistant's read-only tools. Every query runs in its own short transaction under the asker's row-level-security
 * scope, and is further limited to [AiCtx.outlets]. There are no write tools. Money leaves here already formatted in
 * rupees, phone numbers leave masked to the last four digits.
 */
class AiTools(private val db: Db, private val reports: Reports, private val help: HelpIndex) {
    private val tz = ZoneId.of("Asia/Kolkata")
    private val json = Json { ignoreUnknownKeys = true }

    // ------------------------------------------------------------------ specs

    fun specs(ctx: AiCtx, allowDelegate: Boolean): List<ToolSpec> {
        val all = buildList {
            add(spec("get_context", "Who is asking, today's date and time (IST), the outlets you may read and what their screen shows. Call first when unsure.", obj()))
            add(spec("search_help", "Search the Tellex POS help articles for how-to questions (setup, day start/close, billing, devices, printers, cloud, online orders, licence).",
                obj("query" to str("Words to search for, e.g. 'pair kitchen TV'"), required = listOf("query"))))
            add(spec("write_todos", "Show the user a short plan for a multi-step question, and tick steps off as you finish them. Use only for questions needing 3 or more lookups.",
                obj("todos" to arr(obj("text" to str("Step, under 60 characters"), "done" to bool("Finished?"), required = listOf("text", "done")), "The whole list each time"), required = listOf("todos"))))
            if (!ctx.helpOnly) {
                add(spec("sales_summary", "Sales dashboard for a date range: net sales, bills, average bill, discounts, GST, cancellations, payment modes, order channels, busy hours, top items, comparison with last week, and (today, one outlet) running orders and expected cash in drawer.",
                    obj("outlet" to outletArg(), "from" to date("First day"), "to" to date("Last day (inclusive)"), required = listOf("from", "to"))))
                add(spec("analyze", "Flexible totals grouped one way, for questions the summary doesn't answer (e.g. sales by weekday for 3 months, item quantity by day, Swiggy bills by hour). Returns at most 200 rows.",
                    obj("outlet" to outletArg(), "from" to date("First day"), "to" to date("Last day (inclusive)"),
                        "measure" to enumOf(Analyze.MEASURES.keys, "What to total"), "group_by" to enumOf(Analyze.GROUPS, "How to group"),
                        "order_type" to enumOf(Analyze.ORDER_TYPES, "Only this order type"), "payment_mode" to enumOf(Analyze.MODES, "Only this payment mode"),
                        "item" to str("Only items whose name contains this text"), "sort" to enumOf(listOf("value_desc", "value_asc", "key"), "Row order (default value_desc)"),
                        required = listOf("from", "to", "measure", "group_by"))))
                add(spec("find_bills", "Find bills by date range and text (bill number, customer name or phone, Swiggy/Zomato order id) or status. Returns up to 20.",
                    obj("outlet" to outletArg(), "from" to date("First day"), "to" to date("Last day (inclusive)"), "text" to str("Search text"),
                        "status" to enumOf(listOf("PAID", "UNPAID", "VOID"), "Bill status"), required = listOf("from", "to"))))
                add(spec("bill_detail", "One bill in full: items, charges, GST, payments, status and void reason.",
                    obj("outlet" to outletArg(), "bill" to str("Bill number or label as printed, e.g. 1234 or 24-25/1234"), required = listOf("bill"))))
                add(spec("menu_lookup", "Menu items with prices (dine-in, takeaway, delivery, Swiggy, Zomato), category, veg, active and stock.",
                    obj("outlet" to outletArg(), "query" to str("Item name or code (blank = first 30 items)"))))
                add(spec("day_status", "Is the day open now, since when, opening cash, cash sales, expected cash in drawer, running orders and when the outlet last uploaded data.",
                    obj("outlet" to outletArg())))
                add(spec("read_scratch", "Read more of a large tool result that was saved aside (you get its id in the result).",
                    obj("id" to str("Scratch id, e.g. s1"), "offset" to int("Character offset to start from"), required = listOf("id"))))
                if (allowDelegate) add(spec("delegate", "Hand a self-contained sub-question to a helper that has the same data tools and returns a short written summary. Use for heavy comparisons over many periods so your own context stays small. At most 3 per question.",
                    obj("task" to str("The sub-question with every detail it needs: outlet, exact dates, what to compute"), required = listOf("task"))))
            }
        }
        return all
    }

    // ------------------------------------------------------------------ execution

    suspend fun run(ctx: AiCtx, call: ToolCall): JsonObject = when (call.name) {
        "get_context" -> context(ctx)
        "search_help" -> searchHelp(call.args.s("query") ?: throw ToolError("query is required"))
        "sales_summary" -> data(ctx) { salesSummary(ctx, call.args) }
        "analyze" -> data(ctx) { Analyze.run(db, ctx, resolve(ctx, call.args), range(call.args), call.args) }
        "find_bills" -> data(ctx) { findBills(ctx, call.args) }
        "bill_detail" -> data(ctx) { billDetail(ctx, call.args) }
        "menu_lookup" -> data(ctx) { menu(ctx, call.args) }
        "day_status" -> data(ctx) { dayStatus(ctx, call.args) }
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
            "find_bills" -> l("Finding bills", "Found bills", "बिल खोज रहे हैं", "बिल खोजे") + span
            "bill_detail" -> l("Opening bill ", "Opened bill ", "बिल खोल रहे हैं ", "बिल खोला ") + (call.args.s("bill") ?: "").take(20)
            "menu_lookup" -> l("Checking the menu…", "Checked the menu", "मेनू देख रहे हैं…", "मेनू देखा")
            "day_status" -> l("Checking today's status…", "Checked today's status", "आज की स्थिति देख रहे हैं…", "आज की स्थिति देखी")
            "read_scratch" -> l("Reading details…", "Read details", "विवरण पढ़ रहे हैं…", "विवरण पढ़ा")
            "delegate" -> l("Working on a sub-question…", "Finished a sub-question", "एक हिस्सा देख रहे हैं…", "एक हिस्सा पूरा")
            else -> call.name
        }
    }

    private fun prettyDay(d: LocalDate, hi: Boolean): String = d.format(DateTimeFormatter.ofPattern("d MMM", if (hi) java.util.Locale.forLanguageTag("hi-IN") else java.util.Locale.ENGLISH))

    // ------------------------------------------------------------------ tools

    private fun context(ctx: AiCtx): JsonObject = buildJsonObject {
        val now = Instant.ofEpochMilli(ctx.now).atZone(tz)
        put("now", now.format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, h:mm a", java.util.Locale.ENGLISH)) + " IST")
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
        val ids = resolve(ctx, a); val (from, to) = range(a)
        val (f, t) = millis(from, to, ctx.now)
        val names = ctx.outlets.filter { it.id in ids }.joinToString(" + ") { it.name }
        val d = db.tx(ctx.scope) { with(reports) { v2(ids, f, t, ctx.now, names) } }
        return buildJsonObject {
            put("outlets", names); put("from", from.toString()); put("to", to.toString())
            put("net_sales", Money.format(d.net)); put("bills", d.bills); put("average_bill", Money.format(d.avg))
            if (d.avgTarget > 0) put("average_bill_target", Money.format(d.avgTarget))
            put("gross_sales_before_discount", Money.format(d.gross))
            put("discount", Money.format(d.discount)); put("discount_pct_of_sales", pct(d.discountPctBps))
            if (d.discountCapBps > 0) put("discount_alert_above_pct", pct(d.discountCapBps))
            put("gst", Money.format(d.tax)); put("sales_without_gst", Money.format(d.netAfterTax)); put("gst_slabs", d.gstSlabLabel)
            put("cancelled_items", d.cancelledItems); put("cancelled_items_value", Money.format(d.cancelledValue))
            put("voided_bills", d.voids); put("voided_bills_value", Money.format(d.voidValue))
            d.compareNet?.let { put("compare_label", d.compareLabel); put("compare_net_sales", Money.format(it)); if (it > 0) put("change_pct", String.format(java.util.Locale.ROOT, "%+.1f%%", (d.net - it) * 100.0 / it)) }
            putJsonArray("payment_modes") { d.byMode.forEach { m -> add(buildJsonObject { put("mode", m.label); put("amount", Money.format(m.amount)); put("bills", m.count) }) } }
            putJsonArray("order_channels") { d.channelMix.forEach { m -> add(buildJsonObject { put("channel", m.label); put("amount", Money.format(m.amount)); put("bills", m.count) }) } }
            putJsonArray("busy_hours") { d.hourly.filter { it.bills > 0 }.forEach { h -> add(buildJsonObject { put("hour", hour(h.hour)); put("sales", Money.format(h.sales)); put("bills", h.bills); if (h.peak) put("peak", true) }) } }
            putJsonArray("top_items_by_qty") { d.topItems.forEach { i -> add(buildJsonObject { put("item", i.name); put("qty", i.qty); put("value", Money.format(i.amount)) }) } }
            if (d.cancelLog.isNotEmpty()) putJsonArray("recent_cancellations") { d.cancelLog.take(15).forEach { c -> add(buildJsonObject { put("at", time(c.at)); put("item", c.item); put("qty", c.qty); put("value", Money.format(c.value)); put("reason", c.reason); put("by", c.by); put("where", c.table) }) } }
            if (d.dayOpen) {
                put("running_orders_now", d.runningOrders); put("running_value_now", Money.format(d.runningValue))
                if (d.tablesTotal > 0) put("tables_busy_now", "${d.tablesBusy} of ${d.tablesTotal}")
            }
            if (d.cashKnown) putJsonObject("cash_drawer_now") {
                put("opening_float", Money.format(d.openingCash)); put("cash_sales", Money.format(d.cashSales)); put("cash_expenses", Money.format(d.cashOut))
                if (d.otherCash != 0L) put("other_cash_in_out", Money.format(d.otherCash))
                put("expected_cash", Money.format(d.expectedCash))
            }
            put("data_note", "Bills uploaded by the outlet tablet so far; IST.")
        }
    }

    private suspend fun findBills(ctx: AiCtx, a: JsonObject): JsonObject {
        val ids = resolve(ctx, a); val (from, to) = range(a); val (f, t) = millis(from, to, ctx.now)
        val text = a.s("text")?.trim()?.take(40).orEmpty()
        val status = a.s("status")?.takeIf { it in setOf("PAID", "UNPAID", "VOID") }
        val rows = db.tx(ctx.scope) {
            query("""SELECT o.name, b.data FROM sync_rows b JOIN outlets o ON o.id = b.outlet_id
                     WHERE b.outlet_id = ANY(?::uuid[]) AND b.tbl = 'bills' AND NOT b.deleted AND (b.data->>'createdAt')::bigint BETWEEN ? AND ?
                       AND (?::text IS NULL OR b.data->>'status' = ?::text)
                       AND (? = '' OR b.data->>'billLabel' ILIKE '%' || ? || '%' OR b.data->>'billNo' = ? OR b.data->>'customerName' ILIKE '%' || ? || '%'
                            OR b.data->>'customerPhone' LIKE '%' || ? || '%' OR b.data->>'platformRef' ILIKE '%' || ? || '%')
                     ORDER BY (b.data->>'createdAt')::bigint DESC LIMIT 21""", arr(ids), f, t, status, status, text, text, text, text, text, text) { r ->
                r.getString(1) to json.parseToJsonElement(r.getString(2)).jsonObject
            }
        }
        return buildJsonObject {
            put("count_shown", rows.size.coerceAtMost(20)); if (rows.size > 20) put("more", "Only the newest 20 are shown; narrow the search.")
            putJsonArray("bills") {
                rows.take(20).forEach { (outlet, b) ->
                    add(buildJsonObject {
                        if (ids.size > 1) put("outlet", outlet)
                        put("bill", b.s("billLabel").orEmpty()); put("at", time(b.l("createdAt"))); put("type", DashMath.typeLabel(b.s("orderType").orEmpty()))
                        b.s("tableLabel")?.takeIf { it.isNotBlank() }?.let { put("table", it) }
                        b.s("customerName")?.takeIf { it.isNotBlank() }?.let { put("customer", it) }
                        b.s("customerPhone")?.takeIf { it.isNotBlank() }?.let { put("phone", maskPhone(it)) }
                        b.s("platformRef")?.takeIf { it.isNotBlank() }?.let { put("platform_order", it) }
                        put("total", Money.format(b.l("total"))); put("status", b.s("status").orEmpty())
                    })
                }
            }
        }
    }

    private suspend fun billDetail(ctx: AiCtx, a: JsonObject): JsonObject {
        val ids = resolve(ctx, a)
        val q = a.s("bill")?.trim()?.take(40)?.takeIf { it.isNotEmpty() } ?: throw ToolError("bill is required")
        val found = db.tx(ctx.scope) {
            val b = one("""SELECT b.outlet_id, b.row_key, b.data FROM sync_rows b WHERE b.outlet_id = ANY(?::uuid[]) AND b.tbl = 'bills' AND NOT b.deleted
                           AND (b.data->>'billLabel' = ? OR b.data->>'billNo' = ?) ORDER BY (b.data->>'createdAt')::bigint DESC LIMIT 1""", arr(ids), q, q.substringAfterLast('/')) {
                Triple(it.getObject(1) as UUID, it.getString(2), json.parseToJsonElement(it.getString(3)).jsonObject)
            } ?: return@tx null
            val pays = query("SELECT data FROM sync_rows WHERE outlet_id = ? AND tbl = 'payments' AND NOT deleted AND data->>'billId' = ? ORDER BY (data->>'createdAt')::bigint", b.first, b.second) {
                json.parseToJsonElement(it.getString(1)).jsonObject
            }
            b.third to pays
        } ?: throw ToolError("No bill '$q' found. Try find_bills with a date range.")
        val (b, pays) = found
        fun list(k: String) = runCatching { json.parseToJsonElement(b.s(k) ?: "[]") as JsonArray }.getOrNull() ?: JsonArray(emptyList())
        return buildJsonObject {
            put("bill", b.s("billLabel").orEmpty()); put("at", time(b.l("createdAt"))); put("type", DashMath.typeLabel(b.s("orderType").orEmpty()))
            b.s("tableLabel")?.takeIf { it.isNotBlank() }?.let { put("table", it) }
            b.s("customerName")?.takeIf { it.isNotBlank() }?.let { put("customer", it) }
            b.s("customerPhone")?.takeIf { it.isNotBlank() }?.let { put("phone", maskPhone(it)) }
            putJsonArray("items") {
                list("itemsJson").forEach { e -> val i = e as? JsonObject ?: return@forEach
                    add(buildJsonObject { put("item", i.s("name").orEmpty()); put("qty", i.l("qty")); put("rate", Money.format(i.l("rate"))); put("amount", Money.format(i.l("amount")))
                        i.s("detail")?.takeIf { it.isNotBlank() }?.let { put("detail", it) }; if (i.s("isNc") == "true") put("no_charge", true) })
                }
            }
            putJsonArray("charges") { list("chargesJson").forEach { e -> val c = e as? JsonObject ?: return@forEach; add(buildJsonObject { put("label", c.s("label").orEmpty()); put("amount", Money.format(c.l("amount"))) }) } }
            put("items_total", Money.format(b.l("itemsGross"))); put("discount", Money.format(b.l("discount")))
            b.s("discountReason")?.takeIf { it.isNotBlank() }?.let { put("discount_reason", it) }
            put("gst", Money.format(b.l("cgst") + b.l("sgst") + b.l("igst"))); put("round_off", Money.format(b.l("roundOff"))); put("total", Money.format(b.l("total")))
            put("status", b.s("status").orEmpty())
            b.s("voidReason")?.takeIf { it.isNotBlank() }?.let { put("void_reason", it) }
            putJsonArray("payments") { pays.forEach { p -> add(buildJsonObject { put("mode", p.s("mode").orEmpty()); put("amount", Money.format(p.l("amount"))); put("at", time(p.l("createdAt"))) }) } }
        }
    }

    private suspend fun menu(ctx: AiCtx, a: JsonObject): JsonObject {
        val ids = resolve(ctx, a)
        val q = a.s("query")?.trim()?.take(40).orEmpty()
        val rows = db.tx(ctx.scope) {
            query("""SELECT m.data, c.data->>'name' FROM sync_rows m
                     LEFT JOIN sync_rows c ON c.outlet_id = m.outlet_id AND c.tbl = 'categories' AND c.row_key = m.data->>'categoryId'
                     WHERE m.outlet_id = ANY(?::uuid[]) AND m.tbl = 'menu_items' AND NOT m.deleted
                       AND (? = '' OR m.data->>'name' ILIKE '%' || ? || '%' OR m.data->>'nameHi' ILIKE '%' || ? || '%' OR m.data->>'code' = ?)
                     ORDER BY m.data->>'name' LIMIT 31""", arr(ids), q, q, q, q) { json.parseToJsonElement(it.getString(1)).jsonObject to it.getString(2).orEmpty() }
        }
        return buildJsonObject {
            if (rows.size > 30) put("more", "Only 30 shown; search by name.")
            putJsonArray("items") {
                rows.take(30).forEach { (m, cat) ->
                    add(buildJsonObject {
                        put("item", m.s("name").orEmpty()); put("code", m.s("code").orEmpty()); put("category", cat)
                        put("veg", m.s("isVeg") != "0"); put("active", m.s("active") != "0")
                        put("price_dine_in", Money.format(m.l("priceDineIn")))
                        listOf("priceTakeaway" to "price_takeaway", "priceDelivery" to "price_delivery", "priceSwiggy" to "price_swiggy", "priceZomato" to "price_zomato")
                            .forEach { (k, n) -> m.s(k)?.toLongOrNull()?.let { put(n, Money.format(it)) } }
                        if (m.s("trackStock") == "1") put("stock", m.l("stockQty"))
                    })
                }
            }
        }
    }

    private suspend fun dayStatus(ctx: AiCtx, a: JsonObject): JsonObject {
        val ids = resolve(ctx, a)
        val out = buildJsonArray {
            for (id in ids) {
                val name = ctx.outlets.first { it.id == id }.name
                val info = db.tx(ctx.scope) {
                    val wp = one("""SELECT (data->>'openedAt')::bigint, (data->>'openingCash')::bigint FROM sync_rows WHERE outlet_id = ? AND tbl = 'work_periods' AND NOT deleted
                                    AND data->>'closedAt' IS NULL ORDER BY (data->>'openedAt')::bigint DESC LIMIT 1""", id) { it.getLong(1) to it.getLong(2) }
                    val last = one("SELECT c.last_push_at FROM outlets o LEFT JOIN sync_cursors c ON c.device_id = o.main_device WHERE o.id = ?", id) { it.getTimestamp(1)?.time }
                    val d = wp?.let { with(reports) { v2(listOf(id), it.first, ctx.now, ctx.now, name) } }
                    Triple(wp, last, d)
                }
                add(buildJsonObject {
                    put("outlet", name)
                    put("last_upload", info.second?.let { time(it) } ?: "never")
                    val (wp, _, d) = info
                    if (wp == null || d == null) put("day_open", false)
                    else {
                        put("day_open", true); put("opened_at", time(wp.first)); put("opening_float", Money.format(wp.second))
                        put("net_sales_so_far", Money.format(d.net)); put("bills_so_far", d.bills)
                        put("cash_sales", Money.format(d.cashSales)); put("cash_expenses", Money.format(d.cashOut)); put("expected_cash_in_drawer", Money.format(d.expectedCash))
                        put("running_orders", d.runningOrders); put("running_value", Money.format(d.runningValue))
                    }
                })
            }
        }
        return buildJsonObject { put("outlets", out) }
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

    internal fun millis(from: LocalDate, to: LocalDate, now: Long): Pair<Long, Long> =
        from.atStartOfDay(tz).toInstant().toEpochMilli() to minOf(to.plusDays(1).atStartOfDay(tz).toInstant().toEpochMilli() - 1, now)

    private fun time(ms: Long): String = Instant.ofEpochMilli(ms).atZone(tz).format(DateTimeFormatter.ofPattern("d MMM yyyy, h:mm a", java.util.Locale.ENGLISH))
    private fun hour(h: Int) = (if (h % 12 == 0) 12 else h % 12).toString() + (if (h < 12) " AM" else " PM")
    private fun pct(bps: Int) = String.format(java.util.Locale.ROOT, "%.1f%%", bps / 100.0)

    companion object {
        internal fun arr(ids: List<UUID>) = ids.joinToString(",", "{", "}")

        /** Last four digits only: customer numbers never reach the model. */
        fun maskPhone(p: String): String { val d = p.filter(Char::isDigit); return if (d.length >= 4) "xxxxxx" + d.takeLast(4) else "xxxx" }

        internal fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
        internal fun JsonObject.l(k: String): Long = s(k)?.toLongOrNull() ?: s(k)?.toDoubleOrNull()?.toLong() ?: 0L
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
        fun date(desc: String) = buildJsonObject { put("type", "string"); put("description", "$desc, YYYY-MM-DD (IST)") }
        fun enumOf(values: Collection<String>, desc: String) = buildJsonObject { put("type", "string"); put("description", desc); putJsonArray("enum") { values.forEach { add(JsonPrimitive(it)) } } }
        fun arr(items: JsonObject, desc: String) = buildJsonObject { put("type", "array"); put("description", desc); put("items", items) }
        fun outletArg() = str("Outlet id or name from get_context; leave out for all your outlets")
        fun spec(name: String, desc: String, params: JsonObject) = ToolSpec(name, desc, params)
    }
}
