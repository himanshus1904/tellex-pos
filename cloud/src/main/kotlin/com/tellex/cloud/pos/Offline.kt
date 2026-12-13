package com.tellex.cloud.pos

import com.tellex.cloud.Actor
import com.tellex.cloud.Db
import com.tellex.cloud.Dev
import com.tellex.cloud.Secrets
import com.tellex.cloud.Tx
import com.tellex.cloud.denied
import com.tellex.cloud.json
import com.tellex.cloud.uuid
import com.tellex.pos.cloudproto.*
import com.tellex.pos.core.Accounts
import com.tellex.pos.core.BillItem
import com.tellex.pos.core.BillLine
import com.tellex.pos.core.BillMath
import com.tellex.pos.core.ChargeLine
import com.tellex.pos.core.Discount
import com.tellex.pos.core.JournalLines
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.Permissions
import com.tellex.pos.core.PosError
import com.tellex.pos.core.Role
import com.tellex.pos.core.TaxRowDto
import com.tellex.pos.core.TimeUtil
import kotlinx.serialization.builtins.ListSerializer
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.UUID

/**
 * Offline billing on counter devices: the copy a counter keeps ([pack], [running]) and the upload of the bills it made
 * while the internet was down ([upload]). An uploaded bill is saved exactly as it was printed and paid; each one in its
 * own transaction, so one bad bill never holds back the others. Idempotent on the bill's id.
 */
class OfflineBills(private val db: Db, private val screens: Screens, private val events: PosEvents = PosEvents.None) {
    companion object {
        const val KIND = "COUNTER"
        /** How far ahead of the cloud's clock a device's time may be before it is not trusted. */
        const val CLOCK_AHEAD_MS = 10 * 60_000L
        private val FY = Regex("^[0-9]{4}-[0-9]{2}$")
        private val log = LoggerFactory.getLogger("offline")
    }

    private fun requireCounter(dev: Dev) { if (dev.kind != KIND) throw denied("Only a counter device bills offline.") }

    // ---------------------------------------------------------------- the counter's copy

    suspend fun pack(dev: Dev, hello: DeviceHelloV2): CounterPack {
        requireCounter(dev)
        val menu = screens.sellMenu(dev.scope, dev.outletId, dev.businessId)
        return db.tx(dev.scope) {
            val out = dev.outletId
            val cfg = outletCfg(out)
            val profile = with(Docs) { shopProfile(out) }
            val areas = query("SELECT id, name FROM table_areas WHERE outlet_id = ? AND active ORDER BY sort_order, lower(name)", out) { FloorArea(it.uuid("id")!!, it.getString("name")) }
            val tables = query("SELECT id, name, area_id FROM dining_tables WHERE outlet_id = ? AND active ORDER BY sort_order, lower(name)", out) {
                TableLite(it.uuid("id")!!, it.getString("name"), it.uuid("area_id")!!)
            }
            // the PINs that work here when the internet is down. Never the owner's: a copy of a short PIN's check can be
            // tried offline by whoever holds this counter's data, and the owner's PIN can do everything.
            val staff = query("""SELECT id, name, role, pin_hash, pin_salt, pin_version FROM staff WHERE business_id = ? AND active AND pin_hash <> ''
                                 AND role <> 'OWNER'
                                 AND (all_outlets OR id IN (SELECT staff_id FROM staff_outlets WHERE outlet_id = ?)) ORDER BY id""", dev.businessId, out) {
                OfflineStaff(it.uuid("id")!!, it.getString("name"), it.getString("role"), it.getString("pin_hash"), it.getString("pin_salt"), it.getInt("pin_version"))
            }
            val printers = query("""SELECT id, name, connection, address, port, paper_mm, is_bill_printer FROM printers
                                    WHERE outlet_id = ? AND active AND station_device_id = ? ORDER BY id""", out, dev.id) {
                StationPrinter(it.uuid("id")!!, it.getString("name"), it.getString("connection"), it.getString("address"), it.getInt("port"), it.getInt("paper_mm"),
                    it.getBoolean("is_bill_printer"))
            }
            val kitchens = query("""SELECT k.id, k.name, ok.printer_id, COALESCE(ok.print_kot, true) AS print_kot FROM kitchens k
                                    LEFT JOIN outlet_kitchens ok ON ok.kitchen_id = k.id AND ok.outlet_id = ?
                                    WHERE k.business_id = ? AND k.active ORDER BY k.sort_order, k.id""", out, dev.businessId) {
                KitchenRoute(it.uuid("id")!!, it.getString("name"), it.uuid("printer_id"), it.getBoolean("print_kot"))
            }
            val day = one("""SELECT w.id, w.opened_at, COALESCE(s.name, '') AS opened_by, w.opening_cash FROM work_periods w LEFT JOIN staff s ON s.id = w.opened_by
                             WHERE w.outlet_id = ? AND w.closed_at IS NULL""", out) {
                WorkPeriod(it.uuid("id")!!, it.getTimestamp("opened_at").time, it.getString("opened_by"), it.getLong("opening_cash"), null, null, null, null, "")
            }
            val fy = TimeUtil.financialYear(System.currentTimeMillis(), cfg.zone)
            val lastNo = long("SELECT COALESCE(MAX(bill_no), 0) FROM bills WHERE outlet_id = ? AND series = ? AND fy = ?", out, dev.label, fy)
            // the version covers everything except the clock, so an unchanged pack is not downloaded again
            val fingerprint = listOf(
                json.encodeToString(com.tellex.pos.core.ShopProfile.serializer(), profile), json.encodeToString(com.tellex.pos.core.BillingRules.serializer(), cfg.rules),
                menu.version.toString(), json.encodeToString(ListSerializer(SellItemDto.serializer()), menu.items),
                json.encodeToString(ListSerializer(TableLite.serializer()), tables), json.encodeToString(ListSerializer(FloorArea.serializer()), areas),
                json.encodeToString(ListSerializer(OfflineStaff.serializer()), staff), json.encodeToString(ListSerializer(StationPrinter.serializer()), printers),
                json.encodeToString(ListSerializer(KitchenRoute.serializer()), kitchens), day?.id.toString(), fy, lastNo.toString(),
                hello.offlineLimitHours.toString(), hello.entitlement.usable.toString(), hello.entitlement.planExpires.orEmpty(),
                hello.theme?.let { json.encodeToString(com.tellex.pos.cloudproto.ThemeTokens.serializer(), it) }.orEmpty(),
            ).joinToString("\u0001")
            CounterPack(Secrets.sha256(fingerprint).take(24), System.currentTimeMillis(), profile, cfg.rules, menu, areas, tables, staff, printers, kitchens, day,
                dev.label, fy, lastNo, hello.offlineLimitHours, hello.entitlement, hello.theme)
        }
    }

    /** Running orders in full, so the counter can still bill a table if the internet drops. */
    suspend fun running(dev: Dev): List<OrderDto> {
        requireCounter(dev)
        return screens.runningOrders(dev.scope, dev.outletId)
    }

    // ---------------------------------------------------------------- upload

    suspend fun upload(dev: Dev, req: OfflineUploadReq, ip: String): OfflineUploadRes {
        requireCounter(dev)
        if (req.bills.size > OfflineSeries.MAX_BATCH) throw com.tellex.cloud.bad("Send at most ${OfflineSeries.MAX_BATCH} bills at a time.")
        val results = req.bills.map { b ->
            try {
                db.tx(dev.scope) { saveOne(dev, b, ip) }
            } catch (e: PosError) {
                OfflineResult(b.id, "FAILED", message = e.msg.en)
            } catch (e: com.tellex.cloud.ApiError) {
                OfflineResult(b.id, "FAILED", message = e.message.orEmpty())
            } catch (e: Exception) {
                log.error("offline bill ${b.id} from device ${dev.id} could not be saved", e)
                OfflineResult(b.id, "FAILED", message = "Could not save this bill yet. It will be sent again.")
            }
        }
        val failed = results.count { it.status == "FAILED" }
        db.tx(dev.scope) {
            update("UPDATE devices SET pending_offline = ? WHERE id = ?", (req.pending.coerceIn(0, 100_000) + failed), dev.id)
            if (results.any { it.status == "SAVED" }) notify(dev.outletId, "floor", "bills", "day")
        }
        return OfflineUploadRes(results)
    }

    private class Staff(val id: UUID, val name: String, val role: Role)

    private fun Tx.saveOne(dev: Dev, b: OfflineBillUp, ip: String): OfflineResult {
        val out = dev.outletId
        // the same bill sent again (the answer was lost on the way back): nothing more to do
        one("SELECT id FROM bills WHERE id = ? AND outlet_id = ?", b.id, out) { it.uuid("id") }?.let { return OfflineResult(b.id, "ALREADY", it) }
        validate(dev, b)
        // its own series, or that of a removed counter of this outlet (the same device added again keeps its old bills)
        if (b.series != dev.label && one("SELECT 1 FROM devices WHERE outlet_id = ? AND label = ? AND kind = ? AND revoked_at IS NOT NULL", out, b.series, KIND) { 1 } == null)
            rule("This bill belongs to another device's series (${b.series}).", "यह बिल किसी और डिवाइस की सीरीज़ (${b.series}) का है।")
        val review = ArrayList<String>()
        val cfg = outletCfg(out)
        val staff = one("SELECT id, name, role FROM staff WHERE id = ? AND business_id = ?", b.staffId, dev.businessId) {
            Staff(it.uuid("id")!!, it.getString("name"), Role.valueOf(it.getString("role")))
        } ?: rule("The cashier of this bill is not in the staff list.", "इस बिल का कैशियर स्टाफ़ सूची में नहीं है।")
        if (!Permissions.has(staff.role, Perm.BILL_AND_PAY, cfg.rules.ownerOnlyVoid)) review += "${staff.name}'s role cannot take payments."
        if (one("SELECT 1 FROM staff WHERE id = ? AND (all_outlets OR id IN (SELECT staff_id FROM staff_outlets WHERE outlet_id = ?))", staff.id, out) { 1 } == null)
            review += "${staff.name} does not work at this outlet."
        // an approver counts only if their role may approve a discount above the limit
        val approver = b.approverId?.let { a ->
            one("SELECT id, name, role FROM staff WHERE id = ? AND business_id = ?", a, dev.businessId) { Triple(it.uuid("id")!!, it.getString("name"), Role.valueOf(it.getString("role"))) }
        }?.let { (id, name, role) ->
            if (role in Permissions.approverRoles(Perm.HIGH_DISCOUNT, cfg.rules.ownerOnlyVoid)) id to name
            else { review += "$name cannot approve discounts."; null }
        }
        if (one("SELECT id FROM bills WHERE outlet_id = ? AND series = ? AND fy = ? AND bill_no = ?", out, b.series, b.fy, b.billNo) { it.uuid("id") } != null)
            rule("Bill number ${b.label} is already saved for another bill.", "बिल नंबर ${b.label} पहले से किसी और बिल का है।")

        // the device's clock: trusted unless it is ahead of ours
        val now = System.currentTimeMillis()
        var createdAt = b.createdAt; var settledAt = maxOf(b.settledAt, b.createdAt)
        if (settledAt > now + CLOCK_AHEAD_MS) { review += "The counter's clock was ahead; upload time used."; createdAt = now; settledAt = now }
        if (TimeUtil.financialYear(b.createdAt, cfg.zone) != b.fy) review += "The bill's year ${b.fy} does not match its date (check the counter's clock)."

        // the cloud's own sums from the lines, compared with what was printed (prices or settings may have changed meanwhile)
        val discount = when (b.discountKind) { "PERCENT" -> Discount.Percent(b.discountValue.toInt()); "FLAT" -> Discount.Flat(b.discountValue); else -> null }
        val calc = BillMath.compute(cfg.rules, listOf(b.type), b.lines.mapIndexed { i, l ->
            BillItem("$i", l.itemId?.toString(), l.variantId?.toString(), l.name, l.nameHi, l.variantName, l.isVeg, l.unitPrice, l.taxBps, l.qty, l.isNc, true,
                l.addons.joinToString(", ") { "+ ${it.name}" })
        }, discount)
        if (calc.tax.grandTotal != b.total) review += "Total printed ${Money.format(b.total)}; the current settings give ${Money.format(calc.tax.grandTotal)}."
        review += priceDifferences(out, dev.businessId, b)
        if (b.discount > 0 && BillMath.discountBps(calc.tax) > cfg.cashierMaxDiscountBps && approver == null && staff.role !in setOf(Role.OWNER, Role.ADMIN))
            review += "Discount above the cashier's limit without a manager."

        val wp = workPeriodFor(out, b, createdAt, staff.id)
        val late = one("SELECT closed_at IS NOT NULL FROM work_periods WHERE id = ?", wp) { it.getBoolean(1) } == true
        if (late) review += "Its day was already closed: shown as a late bill in that day's report."

        // the cart on this bill may have reached the cloud before the connection dropped: bill the lines it already made
        val (sentOrder, lines) = alreadySent(out, b, review)
        // the order behind the bill: the cached running order, or a new (already settled) one
        val orderId = (sentOrder ?: b.orderId)?.let { billRunningOrder(dev, b, it, lines, wp, staff, review) } ?: newSettledOrder(dev, b, wp, staff)

        val label = b.label
        val billId = b.id
        update("""INSERT INTO bills(id, outlet_id, series, fy, bill_no, bill_label, order_type, table_label, customer_name, customer_phone,
                      items_gross, discount, discount_label, discount_reason, charges, taxable, cgst, sgst, igst, round_off, total, nc_value,
                      items, tax_rows, charge_lines, status, work_period_id, created_by, device_id, offline, created_at, settled_at, uploaded_at)
                  VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PAID', ?, ?, ?, true, ?, ?, now())""",
            billId, out, b.series, b.fy, b.billNo, label, b.type, b.tableLabel.take(120), b.customerName.take(60), b.customerPhone.take(20),
            b.itemsGross, b.discount, b.discountLabel.take(20), b.discountReason.take(120), b.charges.sumOf { it.amount }, b.taxable, b.cgst, b.sgst, b.igst,
            b.roundOff, b.total, b.ncValue,
            Tx.Json(json.encodeToString(ListSerializer(BillLine.serializer()), b.billLines)),
            Tx.Json(json.encodeToString(ListSerializer(TaxRowDto.serializer()), b.taxRows)),
            Tx.Json(json.encodeToString(ListSerializer(ChargeLine.serializer()), b.charges)),
            wp, staff.id, dev.id, Instant.ofEpochMilli(createdAt), Instant.ofEpochMilli(settledAt))
        update("INSERT INTO bill_orders(bill_id, order_id, outlet_id) VALUES (?, ?, ?)", billId, orderId, out)
        update("UPDATE orders SET status = 'SETTLED', bill_id = ?, version = version + 1, updated_at = now() WHERE id = ?", billId, orderId)
        b.payments.forEachIndexed { i, p ->
            update("""INSERT INTO payments(outlet_id, bill_id, mode, amount, reference, work_period_id, created_by, request_id, request_idx, created_at)
                      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", out, billId, p.mode, p.amount, p.reference.trim().take(60), wp, staff.id, "off-$billId", i,
                Instant.ofEpochMilli(settledAt))
        }
        val j = JournalLines("BILL", billId.toString(), "Bill $label (offline)")
        b.payments.forEach { j.dr(when (it.mode) { "CASH" -> Accounts.CASH; "CARD" -> Accounts.CARD; else -> Accounts.UPI }, it.amount) }
        j.cr(Accounts.SALES, b.taxable).cr(Accounts.CGST, b.cgst).cr(Accounts.SGST, b.sgst).cr(Accounts.IGST, b.igst).cr(Accounts.ROUND_OFF, b.roundOff)
        postJournal(out, j, at = Instant.ofEpochMilli(settledAt))
        stockOut(out, orderId, billId, label, staff.id)

        val actor = Actor(staffId = staff.id, deviceId = dev.id, businessId = dev.businessId, outletId = out, name = staff.name, ip = ip)
        posAudit(actor, "BILL_OFFLINE", "bill", billId,
            "$label total=${Money.plain(b.total)} " + b.payments.joinToString { "${it.mode}:${Money.plain(it.amount)}" } +
                (if (review.isEmpty()) "" else " review: " + review.joinToString(" | ")), approver)
        events.billPaid(this, out, billId)
        events.changed(this, out, "floor", "bills", "day")
        return OfflineResult(b.id, "SAVED", billId, review = review.joinToString(" "))
    }

    /**
     * Lines the counter priced itself, compared with today's menu for this outlet and order type. The bill is still saved
     * (the customer already paid what was printed), but a difference is shown for review: prices may have changed while
     * the counter was offline, or the price was changed on the device.
     */
    private fun Tx.priceDifferences(out: UUID, business: UUID, b: OfflineBillUp): List<String> {
        // lines of a running order: the price the cloud fixed when the KOT was sent
        val sent = b.lines.mapNotNull { it.orderItemId }.toSet()
        val fixed = if (sent.isEmpty()) emptyMap() else query("SELECT id, unit_price FROM order_items WHERE id = ANY(?) AND outlet_id = ?", uuids(sent), out) {
            it.uuid("id")!! to it.getLong("unit_price") }.toMap()
        val sentDiffs = b.lines.filter { it.orderItemId != null && !it.isNc }.mapNotNull { l ->
            val was = fixed[l.orderItemId] ?: return@mapNotNull null
            if (was != l.unitPrice) "${l.name.take(40)} printed at ${Money.format(l.unitPrice)}; its KOT price was ${Money.format(was)}." else null
        }
        val own = b.lines.filter { it.itemId != null && it.orderItemId == null && !it.isNc }
        val items = if (own.isEmpty()) emptyMap() else sellItems(out, business, own.mapNotNull { it.itemId }.toSet())
        val diffs = sentDiffs + own.mapNotNull { l ->
            val item = items[l.itemId] ?: return@mapNotNull "${l.name.take(40)} is no longer on the menu."
            val menu = runCatching {
                price(out, business, b.type, listOf(item to Choice(l.variantId, l.addons.mapNotNull { a -> runCatching { UUID.fromString(a.id) }.getOrNull() }))).single().unitPrice
            }.getOrNull() ?: return@mapNotNull "${l.name.take(40)}: its size or add-ons have changed on the menu."
            if (menu != l.unitPrice) "${l.name.take(40)} printed at ${Money.format(l.unitPrice)}; the menu price is ${Money.format(menu)}." else null
        }
        return if (diffs.size <= 5) diffs else diffs.take(5) + "${diffs.size - 5} more lines differ from the menu."
    }

    /** Checks that cannot be fixed by saving the bill as it is: the bill is kept on the device and shown as failed. */
    private fun validate(dev: Dev, b: OfflineBillUp) {
        if (!FY.matches(b.fy) || b.billNo !in 1..99_999_999 || b.label != OfflineSeries.label(b.series, b.fy, b.billNo))
            rule("The bill number is not valid.", "बिल नंबर सही नहीं है।")
        if (b.type !in ORDER_TYPES) rule("Unknown order type.", "अज्ञात ऑर्डर प्रकार।")
        if (b.lines.isEmpty() || b.lines.size > 500 || b.billLines.isEmpty() || b.billLines.size > 500) rule("The bill has no items.", "बिल में कोई आइटम नहीं है।")
        if (b.lines.any { it.qty !in 1..999 || it.unitPrice !in 0..Money.MAX_PAISE || it.taxBps !in 0..2800 }) rule("An item on the bill is not valid.", "बिल का एक आइटम सही नहीं है।")
        val amounts = listOf(b.itemsGross, b.discount, b.taxable, b.cgst, b.sgst, b.igst, b.total, b.ncValue) + b.charges.map { it.amount }
        if (amounts.any { it !in 0..Money.MAX_PAISE } || b.roundOff !in -100..100) rule("The bill's amounts are not valid.", "बिल की राशियाँ सही नहीं हैं।")
        if (b.taxable + b.cgst + b.sgst + b.igst + b.roundOff != b.total) rule("The bill's totals do not add up.", "बिल का जोड़ सही नहीं है।")
        if (b.payments.size > 10 || b.payments.any { it.mode !in OfflineSeries.PAY_MODES || it.amount !in 1..Money.MAX_PAISE })
            rule("Offline bills can only be paid by cash, card or UPI.", "ऑफ़लाइन बिल का भुगतान सिर्फ़ कैश, कार्ड या UPI से हो सकता है।")
        if (b.payments.sumOf { it.amount } != b.total) rule("Payment does not match the bill total.", "भुगतान बिल की राशि के बराबर नहीं है।")
        if (b.discountKind !in setOf("", "PERCENT", "FLAT") || (b.discountKind == "PERCENT" && b.discountValue !in 0..10_000)) rule("Enter a valid discount.", "सही छूट लिखें।")
    }

    /**
     * The day the bill belongs to: the day the counter had open; else the day open at the bill's time; else today's open
     * day; else the next day opened after it; else the last day. A brand-new outlet with no day at all gets one opened.
     */
    private fun Tx.workPeriodFor(out: UUID, b: OfflineBillUp, at: Long, staffId: UUID): UUID {
        val t = Instant.ofEpochMilli(at)
        val id = b.workPeriodId?.let { w -> one("SELECT id FROM work_periods WHERE id = ? AND outlet_id = ?", w, out) { it.uuid("id") } }
            ?: one("""SELECT id FROM work_periods WHERE outlet_id = ? AND opened_at <= ? AND (closed_at IS NULL OR closed_at >= ?)
                      ORDER BY opened_at DESC LIMIT 1""", out, t, t) { it.uuid("id") }
            ?: one("SELECT id FROM work_periods WHERE outlet_id = ? AND closed_at IS NULL", out) { it.uuid("id") }
            ?: one("SELECT id FROM work_periods WHERE outlet_id = ? AND opened_at > ? ORDER BY opened_at LIMIT 1", out, t) { it.uuid("id") }
            ?: one("SELECT id FROM work_periods WHERE outlet_id = ? ORDER BY opened_at DESC LIMIT 1", out) { it.uuid("id") }
            ?: one("INSERT INTO work_periods(outlet_id, opened_at, opened_by, opening_cash, note) VALUES (?, ?, ?, 0, 'Opened for offline bills') RETURNING id",
                out, t, staffId) { it.uuid("id") }
        // the same lock a live bill takes: a day being closed right now finishes first, or waits for this bill
        return one("SELECT id FROM work_periods WHERE id = ? FOR SHARE", id) { it.uuid("id")!! }!!
    }

    /**
     * The counter billed a running order it had cached. Normally the order is still open: its billed lines stay on it and
     * anything added online while the counter was offline moves to a new running order on the same table. If the order
     * was billed or closed online meanwhile, the offline bill is kept on an order of its own and flagged for a check.
     */
    private fun Tx.billRunningOrder(dev: Dev, b: OfflineBillUp, orderId: UUID, lines: List<OfflineLine>, wp: UUID, staff: Staff, review: MutableList<String>): UUID? {
        val out = dev.outletId
        val tableId = one("SELECT table_id FROM orders WHERE id = ? AND outlet_id = ?", orderId, out) { it.uuid("table_id") }
        tableId?.let { one("SELECT id FROM dining_tables WHERE id = ? FOR UPDATE", it) { } }
        val o = orderOf(out, orderId, lock = true)
        if (o == null || o.status != "OPEN") {
            review += "This order was also billed or closed elsewhere while the counter was offline. Check for a double bill."
            return null
        }
        val billed = lines.mapNotNull { it.orderItemId }.toSet()
        val active = query("SELECT id FROM order_items WHERE order_id = ? AND status = 'ACTIVE'", o.id) { it.uuid("id")!! }
        if (!active.containsAll(billed)) review += "Some billed items were cancelled online meanwhile."
        val extra = active.filter { it !in billed }
        // the new lines the counter added offline
        val added = lines.filter { it.orderItemId == null }
        if (added.isNotEmpty()) insertLines(dev, o.id, wp, b, added, staff.id)
        if (extra.isNotEmpty()) {
            // settle this order first (one running order per table), then give the extra items their own running order
            update("UPDATE orders SET status = 'SETTLED', version = version + 1, updated_at = now() WHERE id = ?", o.id)
            val openWp = one("SELECT id FROM work_periods WHERE outlet_id = ? AND closed_at IS NULL", out) { it.uuid("id") } ?: o.workPeriodId
            val no = nextSeq(out, "ORD:$openWp")
            val newId = one("""INSERT INTO orders(outlet_id, order_no, type, table_id, waiter_id, created_by, device_id, work_period_id, customer_id, customer_name, customer_phone, note)
                               SELECT outlet_id, ?, type, table_id, waiter_id, created_by, device_id, ?, customer_id, customer_name, customer_phone, 'Added while the counter was offline'
                               FROM orders WHERE id = ? RETURNING id""", no, openWp, o.id) { it.uuid("id")!! }!!
            update("UPDATE order_items SET order_id = ? WHERE id = ANY(?)", newId, uuids(extra))
            update("""UPDATE kots k SET order_id = ? WHERE k.order_id = ? AND NOT EXISTS (SELECT 1 FROM order_items i WHERE i.kot_id = k.id AND i.order_id <> ?)""",
                newId, o.id, newId)
            posAudit(Actor(staffId = staff.id, deviceId = dev.id, businessId = dev.businessId, outletId = out, name = staff.name), "ORDER_SPLIT_OFFLINE", "order", newId,
                "from #${o.orderNo}: ${extra.size} items added online while the counter was offline")
            review += "${extra.size} item(s) added online meanwhile are on a new running order #$no."
        }
        return o.id
    }

    /**
     * When the counter's send of this cart got no answer, the cloud may still have made its KOT. Those order items are
     * matched to the bill's new lines (same item, size, quantity, add-ons) so they are billed, not added a second time.
     * Returns the order the cart went to (null if it never arrived) and the bill's lines with matched ones linked.
     */
    private fun Tx.alreadySent(out: UUID, b: OfflineBillUp, review: MutableList<String>): Pair<UUID?, List<OfflineLine>> {
        if (b.submitRequestId.isBlank()) return null to b.lines
        val kots = query("SELECT id, order_id FROM kots WHERE outlet_id = ? AND request_id = ?", out, b.submitRequestId) { it.uuid("id")!! to it.uuid("order_id")!! }
        if (kots.isEmpty()) return null to b.lines
        val order = kots.first().second
        if (b.orderId != null && b.orderId != order) {
            review += "The items sent before the connection dropped went to another order. Check for a double KOT."
            return null to b.lines
        }
        class Sent(val id: UUID, val item: UUID?, val variant: UUID?, val qty: Int, val nc: Boolean, val addons: List<String>)
        val sent = query("""SELECT id, menu_item_id, variant_id, qty, is_nc, addons::text AS addons FROM order_items
                            WHERE kot_id = ANY(?) AND order_id = ? AND status = 'ACTIVE' ORDER BY id""", uuids(kots.map { it.first }.toSet()), order) { r ->
            val addons = runCatching { json.decodeFromString(ListSerializer(com.tellex.pos.core.AddonPickDto.serializer()), r.getString("addons") ?: "[]") }.getOrDefault(emptyList())
            Sent(r.uuid("id")!!, r.uuid("menu_item_id"), r.uuid("variant_id"), r.getInt("qty"), r.getBoolean("is_nc"), addons.map { it.id }.sorted())
        }.toMutableList()
        var unmatched = 0
        val lines = b.lines.map { l ->
            if (l.orderItemId != null) return@map l
            val ids = l.addons.map { it.id }.sorted()
            val m = sent.firstOrNull { it.item == l.itemId && it.variant == l.variantId && it.qty == l.qty && it.nc == l.isNc && it.addons == ids }
            if (m == null) { unmatched++; l } else { sent.remove(m); l.linked(m.id) }
        }
        if (unmatched > 0) review += "$unmatched item(s) on this bill did not match what was sent before the connection dropped. Check for a double KOT."
        return order to lines
    }

    private fun OfflineLine.linked(id: UUID) =
        OfflineLine(id, itemId, variantId, name, nameHi, variantName, isVeg, unitPrice, taxBps, qty, note, addons, kitchenId, isNc)

    /** A bill for items sold at the counter while offline: its own order, already settled, with KOTs marked served. */
    private fun Tx.newSettledOrder(dev: Dev, b: OfflineBillUp, wp: UUID, staff: Staff): UUID {
        val out = dev.outletId
        val table = b.tableId?.takeIf { b.type == "DINE_IN" }?.let { t -> one("SELECT id FROM dining_tables WHERE id = ? AND outlet_id = ?", t, out) { it.uuid("id") } }
        val type = if (b.type == "DINE_IN" && table == null) "EXPRESS" else b.type
        val no = nextSeq(out, "ORD:$wp")
        val id = one("""INSERT INTO orders(outlet_id, order_no, type, table_id, status, waiter_id, created_by, device_id, work_period_id, customer_name, customer_phone, note, created_at)
                        VALUES (?, ?, ?, ?, 'SETTLED', ?, ?, ?, ?, ?, ?, 'Billed offline', ?) RETURNING id""",
            out, no, type, table, staff.id, staff.id, dev.id, wp, b.customerName.take(60), b.customerPhone.take(20), Instant.ofEpochMilli(b.createdAt)) { it.uuid("id")!! }!!
        insertLines(dev, id, wp, b, b.lines, staff.id)
        return id
    }

    /** Order lines with one KOT per kitchen section (already printed by the counter, so marked served). */
    private fun Tx.insertLines(dev: Dev, orderId: UUID, wp: UUID, b: OfflineBillUp, lines: List<OfflineLine>, staffId: UUID) {
        val out = dev.outletId
        val kitchens = query("SELECT id FROM kitchens WHERE business_id = ? AND id = ANY(?)", dev.businessId, uuids(lines.mapNotNull { it.kitchenId }.toSet())) { it.uuid("id")!! }.toSet()
        val items = query("SELECT id FROM menu_items WHERE business_id = ? AND id = ANY(?)", dev.businessId, uuids(lines.mapNotNull { it.itemId }.toSet())) { it.uuid("id")!! }.toSet()
        val variants = query("SELECT id FROM item_variants WHERE id = ANY(?)", uuids(lines.mapNotNull { it.variantId }.toSet())) { it.uuid("id")!! }.toSet()
        val groups = LinkedHashMap<UUID?, MutableList<OfflineLine>>()
        lines.forEach { groups.getOrPut(it.kitchenId?.takeIf { k -> k in kitchens }) { ArrayList() } += it }
        groups.entries.forEachIndexed { idx, (kitchen, ls) ->
            val kotNo = nextSeq(out, "KOT:$wp")
            val kotId = one("""INSERT INTO kots(outlet_id, order_id, kot_no, kitchen_id, work_period_id, is_nc, created_by, request_id, request_idx, kitchen_status, created_at)
                               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'SERVED', ?) RETURNING id""",
                out, orderId, kotNo, kitchen, wp, ls.all { it.isNc }, staffId, "off-${b.id}", idx, Instant.ofEpochMilli(b.createdAt)) { it.uuid("id")!! }!!
            batch("""INSERT INTO order_items(outlet_id, order_id, menu_item_id, variant_id, name, name_hi, variant_name, is_veg, unit_price, tax_bps, qty, note, kitchen_id, kot_id, is_nc, addons)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                ls.map { l ->
                    arrayOf(out, orderId, l.itemId?.takeIf { it in items }, l.variantId?.takeIf { it in variants }, l.name.take(80), l.nameHi.take(80), l.variantName.take(40),
                        l.isVeg, l.unitPrice, l.taxBps, l.qty, l.note.take(100), kitchen, kotId, l.isNc,
                        Tx.Json(json.encodeToString(ListSerializer(com.tellex.pos.core.AddonPickDto.serializer()), l.addons)))
                })
        }
    }

    /** Stock of tracked items on the bill's order goes out, as for a bill paid online. */
    private fun Tx.stockOut(out: UUID, orderId: UUID, billId: UUID, label: String, staffId: UUID) {
        val used = query("""SELECT i.menu_item_id, SUM(i.qty) FROM order_items i JOIN menu_items m ON m.id = i.menu_item_id
                            WHERE i.order_id = ? AND i.status = 'ACTIVE' AND m.track_stock GROUP BY i.menu_item_id ORDER BY i.menu_item_id""", orderId) {
            it.getObject(1) as UUID to it.getLong(2)
        }
        used.forEach { (item, qty) ->
            update("""INSERT INTO outlet_item_settings(outlet_id, item_id, stock_qty) VALUES (?, ?, ?)
                      ON CONFLICT (outlet_id, item_id) DO UPDATE SET stock_qty = outlet_item_settings.stock_qty + EXCLUDED.stock_qty, updated_at = now()""", out, item, -qty)
            update("INSERT INTO stock_txns(outlet_id, item_id, type, qty, reason, ref_id, created_by) VALUES (?, ?, 'SALE', ?, ?, ?, ?)",
                out, item, -qty, label, billId, staffId)
        }
    }
}
