package com.tellex.cloud

import com.tellex.pos.core.Money
import com.tellex.pos.recon.OrderAmounts
import com.tellex.pos.recon.PayoutMath
import com.tellex.pos.recon.Rates
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale

/*
 * Payout reconciliation, pure logic: read a platform payout sheet into order lines, match them with the bills the
 * restaurant's device uploaded, and list every difference. Zomato and Swiggy do not publish their file formats and
 * change them, so columns are found by header name (tolerant of spelling, several header blocks, error cells),
 * never by position. Nothing is declared wrong without a rule from the restaurant's own rate card.
 */

/** What a column holds. [sum]: several columns add up (e.g. CGST + SGST on fees). */
enum class PField(val sum: Boolean = false, val amount: Boolean = true) {
    ORDER_ID(amount = false), DATE(amount = false), STATUS(amount = false), UTR(amount = false),
    ORDER_TOTAL, ITEM_TOTAL, RESTAURANT_DISC(true), PACKAGING(true), TAXES(true),
    COMMISSION(true), PAYMENT_FEE(true), GST_ON_FEES(true), TDS(true), TCS(true), GST_BY_PLATFORM(true), OTHER(true), NET,
}

data class PayoutLine(
    val ref: String, val date: LocalDate?, val status: String,
    val orderTotal: Long = 0, val itemTotal: Long = 0, val restaurantDisc: Long = 0, val packaging: Long = 0, val taxes: Long = 0,
    val commission: Long = 0, val paymentFee: Long = 0, val gstOnFees: Long = 0, val tds: Long = 0, val tcs: Long = 0,
    val gstByPlatform: Long = 0, val other: Long = 0, val net: Long = 0, val utr: String = "",
    val raw: Map<String, String> = emptyMap(), val rows: Int = 1,
) {
    val cancelled get() = status == "CANCELLED"
    val deductions get() = commission + paymentFee + gstOnFees + tds + tcs + other
}

class ParsedPayout(val sheet: String, val lines: List<PayoutLine>, val columns: Map<PField, List<String>>, val warnings: List<String>) {
    val has: Set<PField> get() = columns.keys
    val from: LocalDate? get() = lines.mapNotNull { it.date }.minOrNull()
    val to: LocalDate? get() = lines.mapNotNull { it.date }.maxOrNull()
}

object PayoutParser {
    private val WORD = Regex("[^a-z0-9]+")

    /** Which field a header names, or null. Order matters: tax-on-fee columns before fee columns, etc. */
    fun classify(header: String): PField? {
        val low = header.lowercase(Locale.ROOT).trim()
        if (low.isEmpty() || low.length > 150) return null
        val h = low.replace(Regex("[^a-z0-9%]"), "")
        val words = low.split(WORD).filter { it.isNotEmpty() }.toSet()
        fun has(vararg w: String) = w.any { it in h }
        val tax = has("gst", "tax") || "igst" in words || "cgst" in words || "sgst" in words
        if (has("%", "percent") || words.any { it == "rate" || it == "slab" || it == "rating" }) return null
        return when {
            "tds" in words || has("194o") -> PField.TDS
            "tcs" in words -> PField.TCS
            tax && has("behalf", "u/s95", "us95", "95", "paidby", "remitted", "depositedby", "collectedby", "deductedby", "gstdeduction") -> PField.GST_BY_PLATFORM
            tax && has("commission", "servicefee", "fee", "fees", "platform", "service", "charges", "charge") && !has("packag", "packing", "item", "food", "customer", "delivery") -> PField.GST_ON_FEES
            has("netpayable", "netpayout", "finalpayout", "netamount", "payoutamount", "settlementamount", "amountpayable", "netreceivable", "netsettlement",
                "payableamount", "amounttransferred", "netorderpayout", "orderlevelpayout", "transferamount", "netpay", "amounttobepaid", "payabletorestaurant") -> PField.NET
            has("orderid", "orderno", "ordernumber", "ordercode", "orderref") || h == "id" -> PField.ORDER_ID
            "utr" in words || h.startsWith("utr") || has("banktransactionid", "bankreference", "banktxn", "bankutr") -> PField.UTR
            has("date", "time", "placedat", "createdat") && !has("settle", "payout", "payment", "transfer", "credit", "utr", "deliver", "pickup") -> PField.DATE
            has("status", "state") && !has("settle", "payout", "payment", "transfer", "statement") -> PField.STATUS
            tax && !has("packag", "packing") -> PField.TAXES
            has("discount", "promo", "coupon", "offer") && has("restaurant", "merchant", "outlet", "partner", "rest", "res") && !has("zomato", "swiggy", "platform", "aggregator") -> PField.RESTAURANT_DISC
            has("packag", "packing", "containercharge") -> PField.PACKAGING
            has("paymentmechanism", "paymentgateway", "pgfee", "pgcharge", "collectionfee", "collectioncharge", "paymentcollection", "paymentcharge", "paymentfee",
                "transactionfee", "transactioncharge") -> PField.PAYMENT_FEE
            has("commission", "servicefee", "platformfee", "platformservice") -> PField.COMMISSION
            has("itemtotal", "itemstotal", "subtotal", "foodvalue", "itemvalue", "itemsvalue", "foodtotal", "itemamount", "foodamount") -> PField.ITEM_TOTAL
            has("customerpayable", "customerpaid", "ordervalue", "ordertotal", "billamount", "billvalue", "billtotal", "grossordervalue", "orderamount", "totalamount", "grossamount") -> PField.ORDER_TOTAL
            has("otherdeduction", "othercharge", "otherfee", "adjustment", "penalty", "longdistance", "callcenter", "callcentre", "adsdeduction", "marketingfee",
                "subscription", "hyperpure", "recovery", "cancellationcharge", "cancellationfee") -> PField.OTHER
            else -> null
        }
    }

    private class Header(val map: Map<Int, PField>, val names: Map<PField, List<String>>) {
        val fields get() = map.values.toSet()
        val score get() = fields.size
    }

    private fun header(row: List<String>): Header? {
        val map = LinkedHashMap<Int, PField>()
        val names = LinkedHashMap<PField, MutableList<String>>()
        row.forEachIndexed { i, cell ->
            val f = classify(cell) ?: return@forEachIndexed
            if (!f.sum && f in map.values) return@forEachIndexed       // the first such column wins
            map[i] = f; names.getOrPut(f) { ArrayList() } += cell.trim()
        }
        val fields = map.values.toSet()
        if (PField.ORDER_ID !in fields || fields.size < 3 || fields.none { it.amount }) return null
        return Header(map, names)
    }

    /** Amount in paise: "₹1,234.50", "(12.30)", "-12.3", "1.2E3", "Rs. 40". Null when it is not a number. */
    fun paise(s: String): Long? {
        var t = s.trim()
        if (t.isEmpty() || t.startsWith("#") || t == "-" || t == "—") return null
        var neg = false
        if (t.startsWith("(") && t.endsWith(")")) { neg = true; t = t.substring(1, t.length - 1) }
        t = t.replace(Regex("(?i)rs\\.?|inr|₹|,|\\s"), "")
        if (t.startsWith("-") || t.startsWith("−")) { neg = !neg; t = t.substring(1) } else if (t.startsWith("+")) t = t.substring(1)
        if (t.isEmpty() || !Regex("^[0-9.]+([eE][+-]?[0-9]+)?$").matches(t)) return null
        val bd = t.toBigDecimalOrNull() ?: return null
        if (bd.abs() > BigDecimal("100000000000")) return null
        val p = bd.movePointRight(2).setScale(0, RoundingMode.HALF_UP).toLong()
        return if (neg) -p else p
    }

    private val DATE_FORMATS: List<DateTimeFormatter> = listOf("yyyy-MM-dd", "d-M-yyyy", "d/M/yyyy", "d.M.yyyy", "d-MMM-yyyy", "d MMM yyyy", "d-MMM-yy", "d MMM, yyyy",
        "MMM d, yyyy", "MMM d yyyy", "yyyy/MM/dd", "d/M/yy", "d-M-yy", "dd MMMM yyyy", "d MMMM, yyyy").map {
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(it).toFormatter(Locale.ENGLISH)
    }

    /** Order date from an Excel serial number or the usual Indian / ISO text forms (day before month). */
    fun date(s: String): LocalDate? {
        val t = s.trim()
        if (t.isEmpty()) return null
        t.toDoubleOrNull()?.let { n -> return if (n in 20_000.0..80_000.0) LocalDate.of(1899, 12, 30).plusDays(kotlin.math.floor(n).toLong()) else null }
        val tokens = t.split(Regex("\\s+"))
        val tries = linkedSetOf(t, t.substringBefore('T'), tokens[0], tokens.take(3).joinToString(" "), tokens.take(3).joinToString(" ").trimEnd(','))
        for (c in tries) for (f in DATE_FORMATS) runCatching { return LocalDate.parse(c.trim(), f) }
        return null
    }

    fun status(s: String): String {
        val t = s.lowercase(Locale.ROOT)
        return when {
            t.isBlank() -> ""
            listOf("cancel", "reject", "refund", "timeout", "timed out", "fail", "undeliver", "not delivered").any { it in t } -> "CANCELLED"
            listOf("deliver", "complete", "success", "settled", "fulfil", "picked", "paid").any { it in t } -> "DELIVERED"
            else -> s.trim().uppercase(Locale.ROOT).take(30)
        }
    }

    private fun isTotalRow(id: String) = id.lowercase(Locale.ROOT).let { "total" in it || "grand" in it || "summary" in it } || id.none { it.isLetterOrDigit() }

    /**
     * Picks the order-level sheet (the one whose header names the most known columns) and reads its order rows.
     * A sheet can repeat its header part-way down; each new header re-maps the columns from there.
     */
    fun parse(sheets: List<SheetData>): ParsedPayout {
        var best: Pair<SheetData, Int>? = null; var bestScore = -1
        for (s in sheets) {
            for (i in 0 until minOf(s.rows.size, 40)) {
                val h = header(s.rows[i]) ?: continue
                if (h.score > bestScore) { best = s to i; bestScore = h.score }
                break
            }
        }
        val (sheet, start) = best ?: throw bad("No order list found in this file. It needs a column for the order ID and columns for amounts. Upload the order-level payout sheet (.xlsx or .csv).")
        val warnings = ArrayList<String>()
        val names = LinkedHashMap<PField, MutableList<String>>()
        var h = header(sheet.rows[start])!!
        h.names.forEach { (f, n) -> names.getOrPut(f) { ArrayList() }.addAll(n) }
        val merged = LinkedHashMap<String, PayoutLine>()
        var badCells = 0
        for (r in start + 1 until sheet.rows.size) {
            val row = sheet.rows[r]
            val nh = header(row)
            if (nh != null) {
                h = nh
                nh.names.forEach { (f, n) -> val l = names.getOrPut(f) { ArrayList() }; n.forEach { x -> if (x !in l) l += x } }
                continue
            }
            run {
                val vals = HashMap<PField, Long>(); var id = ""; var day: LocalDate? = null; var st = ""; var utr = ""
                val raw = LinkedHashMap<String, String>()
                for ((col, f) in h.map) {
                    val cell = row.getOrNull(col).orEmpty()
                    if (cell.isNotEmpty() && raw.size < 80) raw[h.names[f]?.firstOrNull() ?: f.name] = cell.take(200)
                    when (f) {
                        PField.ORDER_ID -> id = cell.trim()
                        PField.DATE -> day = day ?: date(cell)
                        PField.STATUS -> st = cell
                        PField.UTR -> utr = cell.trim().take(60)
                        else -> {
                            val p = paise(cell)
                            if (p == null && cell.isNotBlank() && !cell.startsWith("#")) badCells++
                            if (p != null) {
                                // deductions are shown positive or negative depending on the file; their size is what counts
                                val v = if (f == PField.NET || f == PField.ORDER_TOTAL || f == PField.ITEM_TOTAL) p else kotlin.math.abs(p)
                                vals[f] = (vals[f] ?: 0) + v
                            }
                        }
                    }
                }
                if (id.isEmpty() || isTotalRow(id) || id.length > 60) return@run
                val line = PayoutLine(id, day, status(st), vals[PField.ORDER_TOTAL] ?: 0, vals[PField.ITEM_TOTAL] ?: 0, vals[PField.RESTAURANT_DISC] ?: 0,
                    vals[PField.PACKAGING] ?: 0, vals[PField.TAXES] ?: 0, vals[PField.COMMISSION] ?: 0, vals[PField.PAYMENT_FEE] ?: 0, vals[PField.GST_ON_FEES] ?: 0,
                    vals[PField.TDS] ?: 0, vals[PField.TCS] ?: 0, vals[PField.GST_BY_PLATFORM] ?: 0, vals[PField.OTHER] ?: 0, vals[PField.NET] ?: 0, utr, raw)
                val key = Match.norm(id).ifEmpty { id }
                // an order can appear more than once (e.g. a refund line); its amounts add up
                merged[key] = merged[key]?.let { o ->
                    o.copy(date = o.date ?: line.date, status = if (line.cancelled || o.status.isEmpty()) line.status.ifEmpty { o.status } else o.status,
                        orderTotal = o.orderTotal + line.orderTotal, itemTotal = o.itemTotal + line.itemTotal, restaurantDisc = o.restaurantDisc + line.restaurantDisc,
                        packaging = o.packaging + line.packaging, taxes = o.taxes + line.taxes, commission = o.commission + line.commission, paymentFee = o.paymentFee + line.paymentFee,
                        gstOnFees = o.gstOnFees + line.gstOnFees, tds = o.tds + line.tds, tcs = o.tcs + line.tcs, gstByPlatform = o.gstByPlatform + line.gstByPlatform,
                        other = o.other + line.other, net = o.net + line.net, utr = o.utr.ifEmpty { line.utr }, rows = o.rows + 1)
                } ?: line
            }
        }
        if (merged.isEmpty()) throw bad("The order list in this file is empty.")
        if (badCells > 0) warnings += "$badCells cells were not numbers and were read as blank."
        if (PField.DATE !in names) warnings += "No order date column: orders missing from the payout cannot be checked."
        if (PField.NET !in names) warnings += "No net payout column: the payout total cannot be checked."
        if (merged.values.any { it.rows > 1 }) warnings += "${merged.values.count { it.rows > 1 }} orders appear on more than one row; their amounts were added together."
        return ParsedPayout(sheet.name, merged.values.toList(), names, warnings)
    }
}

/** A bill from the device, as uploaded. Amounts in paise. */
data class PosBill(val key: String, val label: String, val day: LocalDate, val status: String, val ref: String,
                   val itemsGross: Long, val discount: Long, val charges: Long, val tax: Long, val total: Long)

data class RateRow(val from: LocalDate, val rates: Rates, val tolOrder: Long, val tolPayout: Long)
data class Receipt(val windowStart: LocalDate, val windowEnd: LocalDate, val received: Long, val utr: String)

data class Issue(val category: String, val orderRef: String = "", val billLabel: String = "", val expected: Long = 0, val actual: Long = 0, val details: String = "")

@kotlinx.serialization.Serializable
data class ReconSummary(
    val platform: String, val sheet: String, val from: String?, val to: String?,
    val lines: Int, val delivered: Int, val cancelled: Int, val matched: Int, val partialIds: Int,
    val orderTotal: Long, val commission: Long, val paymentFee: Long, val gstOnFees: Long, val tds: Long, val tcs: Long, val gstByPlatform: Long, val other: Long,
    val net: Long, val expectedDeductions: Long, val actualDeductions: Long, val received: Long?, val difference: Long?,
    val issues: Map<String, Int>, val columns: Map<String, List<String>>, val warnings: List<String>,
)

class ReconResult(val issues: List<Issue>, val summary: ReconSummary)

object Match {
    const val MISSING_IN_PAYOUT = "MISSING_IN_PAYOUT"; const val MISSING_IN_POS = "MISSING_IN_POS"; const val SUGGESTED_MATCH = "SUGGESTED_MATCH"
    const val STATUS_MISMATCH = "STATUS_MISMATCH"; const val AMOUNT_MISMATCH = "AMOUNT_MISMATCH"
    const val COMMISSION_WRONG = "COMMISSION_WRONG"; const val PAYMENT_FEE_WRONG = "PAYMENT_FEE_WRONG"; const val TAX_ON_FEES_WRONG = "TAX_ON_FEES_WRONG"
    const val TDS_WRONG = "TDS_WRONG"; const val TCS_WRONG = "TCS_WRONG"; const val CANCELLATION_DEDUCTION = "CANCELLATION_DEDUCTION"
    const val OTHER_DEDUCTION = "OTHER_DEDUCTION"; const val UNEXPLAINED_DEDUCTION = "UNEXPLAINED_DEDUCTION"
    const val PAYOUT_SHORT = "PAYOUT_SHORT"; const val PAYOUT_EXCESS = "PAYOUT_EXCESS"; const val NO_RATE_CARD = "NO_RATE_CARD"

    /** Same order id however it was typed: case, spaces, '#', dashes and leading zeros ignored. */
    fun norm(s: String) = s.uppercase(Locale.ROOT).filter { it.isLetterOrDigit() }.trimStart('0')
    fun digits(s: String) = s.filter { it.isDigit() }.trimStart('0')

    private fun rs(p: Long) = Money.format(p)

    /** Above this share of orders, the same per-order difference means the file's columns were misread, not 500 real errors. */
    private const val SYSTEMIC = 0.5

    fun run(platform: String, p: ParsedPayout, billsIn: List<PosBill>, cards: List<RateRow>, receipts: List<Receipt>): ReconResult {
        val issues = ArrayList<Issue>()
        val warnings = ArrayList(p.warnings)
        val from = p.from; val to = p.to
        val bills = billsIn.filter { it.status != "DELETED" }
        // the card in force on the order's day; orders older than every card use the earliest one (and say so)
        var olderThanCards = 0
        fun card(d: LocalDate): RateRow? = cards.filter { !it.from.isAfter(d) }.maxByOrNull { it.from } ?: cards.minByOrNull { it.from }?.also { olderThanCards++ }
        val defaultTol = cards.maxByOrNull { it.from }?.tolOrder ?: 100L

        // ---------- stage 1: order to payout line ----------
        val freeBills = LinkedHashSet<Int>(bills.indices.toList())
        val pairs = ArrayList<Pair<PayoutLine, PosBill>>()
        val unmatched = ArrayList<PayoutLine>()
        val byNorm = HashMap<String, MutableList<Int>>(); val byDigits = HashMap<String, MutableList<Int>>()
        bills.forEachIndexed { i, b ->
            val n = norm(b.ref); if (n.isNotEmpty()) byNorm.getOrPut(n) { ArrayList() } += i
            val d = digits(b.ref); if (d.length >= 6) byDigits.getOrPut(d) { ArrayList() } += i
        }
        fun take(cands: List<Int>?): Int? {
            val free = cands?.filter { it in freeBills } ?: return null
            // a voided bill re-billed under the same order id: the live bill is the match
            return free.firstOrNull { bills[it].status != "VOID" } ?: free.firstOrNull()
        }
        for (l in p.lines) {
            val i = take(byNorm[norm(l.ref)]) ?: digits(l.ref).takeIf { it.length >= 6 }?.let { take(byDigits[it]) }
            if (i != null) { freeBills.remove(i); pairs += l to bills[i] } else unmatched += l
        }
        // pass 2: hand-typed ids are often the last digits of the real id; the amount must agree too
        var partial = 0
        val billDigits = bills.map { digits(it.ref) }
        val stillUnmatched = ArrayList<PayoutLine>()
        for (l in unmatched) {
            val ld = digits(l.ref)
            val tol = defaultTol
            val c = if (ld.length < 4 || l.orderTotal <= 0) emptyList() else freeBills.filter { i ->
                val bd = billDigits[i]
                bd.length >= 4 && (ld.endsWith(bd) || bd.endsWith(ld)) && kotlin.math.abs(bills[i].total - l.orderTotal) <= tol
            }
            if (c.size == 1) { freeBills.remove(c[0]); pairs += l to bills[c[0]]; partial++ } else stillUnmatched += l
        }
        // pass 3: no usable id: same day ±1 and same amount, unique both ways — a person confirms
        val suggestedBills = HashSet<Int>(); val suggestedLines = HashSet<PayoutLine>()
        for (l in stillUnmatched) {
            val d = l.date ?: continue
            if (l.orderTotal <= 0) continue
            val c = freeBills.filter { i -> i !in suggestedBills && kotlin.math.abs(bills[i].day.toEpochDay() - d.toEpochDay()) <= 1 && kotlin.math.abs(bills[i].total - l.orderTotal) <= defaultTol }
            if (c.size != 1) continue
            val b = bills[c[0]]
            val rivals = stillUnmatched.count { o -> o.date != null && o.orderTotal > 0 && kotlin.math.abs(b.day.toEpochDay() - o.date.toEpochDay()) <= 1 && kotlin.math.abs(b.total - o.orderTotal) <= defaultTol }
            if (rivals != 1) continue
            suggestedBills += c[0]; suggestedLines += l
            issues += Issue(SUGGESTED_MATCH, l.ref, b.label, b.total, l.orderTotal, "Possibly bill ${b.label} (${b.ref.ifBlank { "no order id" }}): same day and amount. Check and resolve.")
        }
        for (l in stillUnmatched) if (l !in suggestedLines) {
            when {
                // a cancelled order that was never billed is normal; only money taken for it needs a look
                l.cancelled && l.deductions > defaultTol -> issues += Issue(CANCELLATION_DEDUCTION, l.ref, "", 0, l.deductions, "Deductions on a cancelled order (no bill here). Check who bears this cancellation under your agreement.")
                l.cancelled -> {}
                else -> issues += Issue(MISSING_IN_POS, l.ref, "", 0, l.orderTotal.takeIf { it != 0L } ?: l.net, "${platform.cap()} paid or charged for this order but there is no bill for it here.")
            }
        }
        if (from != null && to != null) {
            for (i in freeBills) {
                if (i in suggestedBills) continue
                val b = bills[i]
                if (b.status == "VOID" || b.day.isBefore(from) || b.day.isAfter(to)) continue
                issues += Issue(MISSING_IN_PAYOUT, b.ref, b.label, b.total, 0, "Billed on ${b.day} but not in this payout file.")
            }
        }

        // ---------- stage 2: each matched order, expected vs actual ----------
        val perOrder = ArrayList<Issue>()
        var expDed = 0L; var actDed = 0L; var noCard = 0
        for ((l, b) in pairs) {
            if (l.cancelled && b.status != "VOID") issues += Issue(STATUS_MISMATCH, l.ref, b.label, b.total, 0, "Cancelled on ${platform.cap()} but billed here as ${b.status.lowercase()}. Void the bill or claim it.")
            if (!l.cancelled && b.status == "VOID") issues += Issue(STATUS_MISMATCH, l.ref, b.label, 0, l.orderTotal, "Voided here but ${platform.cap()} shows it delivered.")
            if (l.cancelled) {
                val d = l.deductions
                if (d > defaultTol) issues += Issue(CANCELLATION_DEDUCTION, l.ref, b.label, 0, d, "Deductions on a cancelled order. Check who bears this cancellation under your agreement.")
                continue
            }
            if (PField.ORDER_TOTAL in p.has && l.orderTotal > 0 && kotlin.math.abs(l.orderTotal - b.total) > defaultTol)
                perOrder += Issue(AMOUNT_MISMATCH, l.ref, b.label, b.total, l.orderTotal, "Order value ${rs(l.orderTotal)} in the file, bill ${rs(b.total)} here.")
            val rc = card(l.date ?: b.day)
            if (rc == null) { noCard++; continue }
            val tol = rc.tolOrder
            val useFile = PField.ITEM_TOTAL in p.has && l.itemTotal > 0
            val tax = if (PField.TAXES in p.has && l.taxes > 0) l.taxes else if (PField.GST_BY_PLATFORM in p.has && l.gstByPlatform > 0) l.gstByPlatform else b.tax
            val amounts = if (useFile) OrderAmounts(l.itemTotal, l.restaurantDisc, l.packaging, tax, l.orderTotal.takeIf { it > 0 } ?: (l.itemTotal - l.restaurantDisc + l.packaging + tax))
                          else OrderAmounts(b.itemsGross, b.discount, b.charges, b.tax, b.total)
            val e = PayoutMath.expected(amounts, rc.rates)
            fun check(f: PField, cat: String, name: String, exp: Long, act: Long) {
                if (f !in p.has) return
                expDed += exp; actDed += act
                if (kotlin.math.abs(act - exp) > tol) perOrder += Issue(cat, l.ref, b.label, exp, act,
                    if (act > exp) "$name ${rs(act)} charged; your rate card gives ${rs(exp)}." else "$name ${rs(act)} charged; your rate card gives ${rs(exp)} (less than expected).")
            }
            check(PField.COMMISSION, COMMISSION_WRONG, "Commission", e.commission, l.commission)
            check(PField.PAYMENT_FEE, PAYMENT_FEE_WRONG, "Payment fee", e.paymentFee, l.paymentFee)
            // GST on fees is checked against the fees actually charged, so a wrong commission is not reported twice
            if (PField.GST_ON_FEES in p.has) {
                val base = (if (PField.COMMISSION in p.has) l.commission else e.commission) + (if (PField.PAYMENT_FEE in p.has) l.paymentFee else e.paymentFee) + e.fixedFee
                check(PField.GST_ON_FEES, TAX_ON_FEES_WRONG, "GST on fees", Money.divRound(base * rc.rates.gstOnFeesBps.coerceIn(0, 10_000), 10_000), l.gstOnFees)
            }
            check(PField.TDS, TDS_WRONG, "TDS", e.tds, l.tds)
            if (PField.TCS in p.has) {
                expDed += e.tcs; actDed += l.tcs
                if (kotlin.math.abs(l.tcs - e.tcs) > tol) perOrder += Issue(TCS_WRONG, l.ref, b.label, e.tcs, l.tcs,
                    if (e.tcs == 0L) "TCS ${rs(l.tcs)} charged on a food order; the platform pays GST on food itself, so TCS is normally nil." else "TCS ${rs(l.tcs)} charged; your rate card gives ${rs(e.tcs)}.")
            }
            if (l.other > tol) perOrder += Issue(OTHER_DEDUCTION, l.ref, b.label, 0, l.other, "Other deductions (${p.columns[PField.OTHER].orEmpty().joinToString(", ").take(120)}). Check they were agreed.")
            // money no column explains: what the customer paid, less every deduction shown, should be the payout
            if (PField.NET in p.has && PField.ORDER_TOTAL in p.has && l.orderTotal > 0) {
                val gst = if (PField.GST_BY_PLATFORM in p.has) l.gstByPlatform else if (rc.rates.platformPaysGst) tax else 0
                val residual = l.orderTotal - l.deductions - gst - l.net
                if (residual > tol) perOrder += Issue(UNEXPLAINED_DEDUCTION, l.ref, b.label, l.orderTotal - l.deductions - gst, l.net, "${rs(residual)} less was paid than the order value minus the deductions shown.")
            }
        }
        if (olderThanCards > 0) warnings += "$olderThanCards orders are older than the first rate card; its rates were used for them."
        if (noCard > 0) { issues += Issue(NO_RATE_CARD, "", "", 0, 0, "No ${platform.cap()} rate card on the POS for $noCard orders, so commission and fees were not checked. Add it under Payouts → Rate card on the POS."); }
        // a difference on most orders means a column was misread or the rate card is out of date: one notice, not hundreds
        val delivered = pairs.count { !it.first.cancelled }
        perOrder.groupBy { it.category }.forEach { (cat, list) ->
            if (delivered >= 10 && list.size > delivered * SYSTEMIC) {
                issues += Issue(cat, "", "", list.sumOf { it.expected }, list.sumOf { it.actual }, "${list.size} of $delivered orders differ. Check the rate card on the POS, or that the file's columns were read correctly (see Columns).")
                warnings += "${cat.lowercase().replace('_', ' ')}: ${list.size} of $delivered orders differ — shown as one issue."
            } else issues += list
        }

        // ---------- stage 3: payout to bank ----------
        val fileNet = p.lines.sumOf { it.net }
        var received: Long? = null; var difference: Long? = null
        if (PField.NET in p.has) {
            val utrs = p.lines.map { it.utr.uppercase() }.filter { it.isNotBlank() }.toSet()
            val byUtr = receipts.filter { it.utr.isNotBlank() && it.utr.uppercase() in utrs }
            val rec = byUtr.ifEmpty { if (from != null && to != null) receipts.filter { !it.windowEnd.isBefore(from) && !it.windowStart.isAfter(to) } else emptyList() }
            if (rec.isNotEmpty()) {
                received = rec.sumOf { it.received }; difference = received - fileNet
                val tolPayout = cards.maxByOrNull { it.from }?.tolPayout ?: 1000L
                if (difference < -tolPayout) issues += Issue(PAYOUT_SHORT, "", "", fileNet, received, "The file says ${rs(fileNet)}; ${rs(received)} was recorded as received on the POS.")
                else if (difference > tolPayout) issues += Issue(PAYOUT_EXCESS, "", "", fileNet, received, "The file says ${rs(fileNet)}; ${rs(received)} was recorded as received on the POS.")
            } else warnings += "No payout recorded on the POS for this period yet, so the bank amount was not checked."
        }

        val sumOf = { f: (PayoutLine) -> Long -> p.lines.sumOf(f) }
        val summary = ReconSummary(platform, p.sheet, from?.toString(), to?.toString(), p.lines.size, p.lines.count { !it.cancelled }, p.lines.count { it.cancelled },
            pairs.size, partial, sumOf { it.orderTotal }, sumOf { it.commission }, sumOf { it.paymentFee }, sumOf { it.gstOnFees }, sumOf { it.tds }, sumOf { it.tcs },
            sumOf { it.gstByPlatform }, sumOf { it.other }, fileNet, expDed, actDed, received, difference,
            issues.groupingBy { it.category }.eachCount(), p.columns.mapKeys { it.key.name }, warnings)
        return ReconResult(issues, summary)
    }

    private fun String.cap() = lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
}
