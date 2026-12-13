package com.tellex.cloud

import com.tellex.cloud.pos.notify
import com.tellex.pos.cloudproto.ThemeDto
import com.tellex.pos.cloudproto.ThemeReq
import com.tellex.pos.cloudproto.ThemeTokens
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.core.Validators
import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.util.UUID

// ---------------------------------------------------------------- website DTOs (businesses, outlets, profile, settings)

/** [theme] is the restaurant's colour set, or null for the DineX default (every screen already carries the default). */
@Serializable class BusinessDto(val id: String, val name: String, val role: String, val status: String, val city: String = "", val outlets: List<OutletSummary> = emptyList(),
    val theme: ThemeTokens? = null)
@Serializable class OutletSummary(val id: String, val name: String, val status: String, val plan: String, val planExpires: String?, val addons: List<String>,
    val usable: Boolean, val reason: String = "", val setupDone: Boolean = false, val role: String = "")
@Serializable class SignupReq(val businessName: String, val outletName: String = "", val city: String = "", val ownerName: String = "")
@Serializable class NewBusinessReq(val name: String, val city: String = "", val ownerPhone: String, val ownerName: String = "", val outletName: String = "",
    val plan: String = "", val planExpires: String? = null)
@Serializable class NewOutletReq2(val name: String)
@Serializable class BusinessStatusReq(val status: String, val note: String = "")
@Serializable class OutletProfile(
    val name: String, val address: String = "", val phone: String = "", val email: String = "", val gstin: String = "", val fssai: String = "",
    val stateName: String = "", val timezone: String = "Asia/Kolkata", val billFooter: String = "", val billPrefix: String = "", val billStartNo: Long = 1,
    val taxMode: String = "GST_REGULAR", val priceInclusive: Boolean = false, val interState: Boolean = false, val defaultTaxBps: Int = 500,
    val roundOff: Boolean = true, val upiId: String = "", val upiName: String = "", val printUpiQr: Boolean = true, val setupDone: Boolean = false,
)
@Serializable class OutletSettingsDto(
    val parcelChargeType: String = "NONE", val parcelChargeValue: Long = 0, val deliveryChargeType: String = "NONE", val deliveryChargeValue: Long = 0,
    val cashierMaxDiscountBps: Int = 1000, val idleLockMinutes: Int = 10, val autoPrintKot: Boolean = true, val autoPrintBill: Boolean = true,
    val billCopies: Int = 1, val kotCopies: Int = 1, val blockOutOfStock: Boolean = false, val ownerOnlyVoid: Boolean = true, val walletBonusBps: Int = 0,
    val avgBillTarget: Long = 0, val discountCapBps: Int = 500, val reportEmail: String = "", val offlineLimitHours: Int = 72,
)
@Serializable class BizMemberDto(val phone: String, val name: String, val role: String, val allOutlets: Boolean, val outlets: List<String>)
@Serializable class BizMemberReq(val phone: String, val name: String = "", val role: String, val allOutlets: Boolean = true, val outlets: List<String> = emptyList())
@Serializable class AdminBusiness(val id: String, val name: String, val city: String, val status: String, val source: String, val ownerPhone: String, val ownerName: String,
    val createdAt: Long, val note: String, val outlets: List<AdminOutletRow>)
@Serializable class AdminOutletRow(val id: String, val name: String, val status: String, val plan: String, val planExpires: String?, val addons: String, val note: String,
    val devices: Int, val lastSeen: Long?, val maxDevices: Int, val aiCap: Int, val aiUsed: Int)
@Serializable class PlatformAdminDto(val phone: String, val name: String, val fromServer: Boolean)
@Serializable class PlatformAdminReq(val phone: String, val name: String = "")
@Serializable class PlatformSettingsDto(val signupEnabled: Boolean, val trialDays: Int)
@Serializable class OutletPlanReq(val status: String? = null, val plan: String? = null, val planExpires: String? = null, val addons: String? = null,
    val maxDevices: Int? = null, val aiMonthlyCap: Int? = null, val note: String? = null)

/** Whether an outlet may be used right now, and if not, why (shown to the user as is). */
data class OutletState(val businessId: UUID, val name: String, val status: String, val businessStatus: String, val planExpires: LocalDate?, val zone: String) {
    val usable: Boolean get() = reason == null
    val reason: String? get() = when {
        businessStatus == "STOPPED" -> "This restaurant's Tellex account is stopped. Contact your Account Manager."
        status == "SUSPENDED" -> "This outlet is paused. Contact your Account Manager."
        planExpires != null && planExpires.isBefore(LocalDate.now(TimeUtil.zoneOf(zone))) ->
            if (status == "TRIAL") "The free trial has ended. Contact your Account Manager to activate." else "The plan has ended. Contact your Account Manager to renew."
        else -> null
    }
}

object Roles {
    /** Website roles. OWNER can do everything; MANAGER everything except people, outlets and the plan; ACCOUNTANT reads and money work. */
    val WEB = setOf("OWNER", "MANAGER", "ACCOUNTANT")
    const val SUPPORT = "SUPPORT"
}

/** Businesses, outlets, onboarding (Tellex-created and self sign-up), outlet profile and settings, business members. */
class Tenancy(private val db: Db, private val cfg: CloudConfig) {

    // ---------------------------------------------------------------- access helpers (used by every website feature)

    /** The caller's role in [business]. Tellex admins who are not members get SUPPORT (read-only, audited). */
    fun Tx.businessRole(me: Me, business: UUID): String =
        one("SELECT role FROM business_members WHERE business_id = ? AND account_id = ?", business, me.id) { it.getString(1) }
            ?: if (me.admin) Roles.SUPPORT else throw notFound("Business not found.")

    /** The caller's role at [outlet] (business role, limited to their outlets) and the outlet's business. */
    fun Tx.outletRole(me: Me, outlet: UUID): Pair<String, UUID> {
        val b = one("SELECT business_id FROM outlets WHERE id = ?", outlet) { it.uuid("business_id")!! } ?: throw notFound("Outlet not found.")
        val r = one("""SELECT m.role FROM business_members m WHERE m.business_id = ? AND m.account_id = ?
                       AND (m.all_outlets OR EXISTS (SELECT 1 FROM outlet_members om WHERE om.outlet_id = ? AND om.account_id = m.account_id))""", b, me.id, outlet) { it.getString(1) }
            ?: one("SELECT role FROM outlet_members WHERE outlet_id = ? AND account_id = ?", outlet, me.id) { it.getString(1) }
            ?: if (me.admin) Roles.SUPPORT else throw notFound("Outlet not found.")
        return r to b
    }

    /** Refuses unless the caller holds one of [allowed] at [outlet]; Tellex support may only read. */
    fun Tx.requireOutlet(me: Me, outlet: UUID, vararg allowed: String): Pair<String, UUID> {
        val (role, b) = outletRole(me, outlet)
        if (role == Roles.SUPPORT) {
            if (allowed.isEmpty()) { audit(me.id, outlet, "SUPPORT_VIEW", "", ""); return role to b }
            throw denied("Tellex support can only look, not change.")
        }
        if (allowed.isNotEmpty() && role !in allowed) throw denied("Your role ($role) cannot do this.")
        return role to b
    }

    fun Tx.requireBusiness(me: Me, business: UUID, vararg allowed: String): String {
        val role = businessRole(me, business)
        if (role == Roles.SUPPORT) {
            if (allowed.isEmpty()) { auditAs(Actor(accountId = me.id, businessId = business), "SUPPORT_VIEW", ""); return role }
            throw denied("Tellex support can only look, not change.")
        }
        if (allowed.isNotEmpty() && role !in allowed) throw denied("Your role ($role) cannot do this.")
        return role
    }

    /**
     * The outlets of [business] the caller may read, with their role there: all of them for a member with every outlet
     * (and for Tellex support, audited by [requireBusiness]); else only the outlets they were given.
     */
    fun Tx.visibleOutlets(me: Me, business: UUID): Pair<String, List<UUID>> {
        val role = requireBusiness(me, business)
        val all = role == Roles.SUPPORT ||
            one("SELECT all_outlets FROM business_members WHERE business_id = ? AND account_id = ?", business, me.id) { it.getBoolean(1) } == true
        val ids = if (all) query("SELECT id FROM outlets WHERE business_id = ? ORDER BY created_at", business) { it.uuid("id")!! }
            else query("""SELECT o.id FROM outlets o JOIN outlet_members m ON m.outlet_id = o.id AND m.account_id = ?
                          WHERE o.business_id = ? ORDER BY o.created_at""", me.id, business) { it.uuid("id")!! }
        return role to ids
    }

    fun Tx.outletState(outlet: UUID): OutletState =
        one("""SELECT o.business_id, o.name, o.status, o.plan_expires, o.timezone, b.status AS bstatus FROM outlets o JOIN businesses b ON b.id = o.business_id WHERE o.id = ?""", outlet) {
            OutletState(it.uuid("business_id")!!, it.getString("name"), it.getString("status"), it.getString("bstatus"), it.getDate("plan_expires")?.toLocalDate(), it.getString("timezone"))
        } ?: throw notFound("Outlet not found.")

    private fun Tx.setting(key: String, def: String): String = one("SELECT value FROM platform_settings WHERE key = ?", key) { it.getString(1) } ?: def

    // ---------------------------------------------------------------- my businesses

    suspend fun mine(me: Me): List<BusinessDto> = db.tx(me.webScope) {
        val bs = query("""SELECT b.id, b.name, b.status, b.city, m.role, m.all_outlets, b.theme_primary FROM business_members m JOIN businesses b ON b.id = m.business_id
                          WHERE m.account_id = ? ORDER BY b.name""", me.id) { r -> listOf(r.uuid("id")!!, r.getString("name"), r.getString("status"), r.getString("city"), r.getString("role"), r.getBoolean("all_outlets"), r.getString("theme_primary")) }
        bs.map { row ->
            val bid = row[0] as UUID; val all = row[5] as Boolean
            val outlets = query("""SELECT id, name, status, plan, plan_expires, addons, setup_done FROM outlets WHERE business_id = ?
                                   AND (? OR id IN (SELECT outlet_id FROM outlet_members WHERE account_id = ?)) ORDER BY created_at""", bid, all, me.id) { o ->
                listOf(o.uuid("id")!!, o.getString("name"), o.getString("status"), o.getString("plan"), o.getDate("plan_expires")?.toString(), o.getString("addons"), o.getBoolean("setup_done"))
            }.map { o ->
                val st = outletState(o[0] as UUID)
                OutletSummary(o[0].toString(), o[1] as String, o[2] as String, o[3] as String, o[4] as String?, (o[5] as String).split(',').map(String::trim).filter(String::isNotEmpty),
                    st.usable, st.reason.orEmpty(), o[6] as Boolean, row[4] as String)
            }
            BusinessDto(bid.toString(), row[1] as String, row[4] as String, row[2] as String, row[3] as String, outlets, Theme.tokensFor(row[6] as String?))
        }
    }

    // ---------------------------------------------------------------- self sign-up

    suspend fun signup(me: Me, r: SignupReq, ip: String): BusinessDto {
        val name = Validators.cleanName(r.businessName, 80)
        if (name.length < 2) throw bad("Enter the restaurant name.")
        val outletName = Validators.cleanName(r.outletName.ifBlank { r.businessName }, 80)
        val id = db.tx(Scope.SYSTEM) {
            if (setting("signup_enabled", "true") != "true") throw denied("New sign-ups are closed right now. Contact your Account Manager.")
            if (long("SELECT COUNT(*) FROM business_members WHERE account_id = ? AND role = 'OWNER'", me.id) >= 3)
                throw bad("You already have restaurants on Tellex. Contact your Account Manager to add more.")
            if (long("SELECT COUNT(*) FROM businesses WHERE source = 'SIGNUP' AND created_at > now() - interval '1 day'") >= 200)
                throw ApiError(io.ktor.http.HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many sign-ups today. Please try again tomorrow.")
            val days = setting("trial_days", "14").toIntOrNull()?.coerceIn(1, 90) ?: 14
            val b = createBusiness(me.id, name, r.city, "PENDING", "SIGNUP")
            addMember(b, me.id, "OWNER", me.id)
            createOutlet(b, outletName, me.id, "TRIAL", "TRIAL", LocalDate.now(TimeUtil.INDIA).plusDays(days.toLong()))
            ensureOwnerStaff(b, me.id, Validators.cleanName(r.ownerName).ifEmpty { me.name.ifEmpty { "Owner" } })
            auditAs(Actor(accountId = me.id, businessId = b, ip = ip), "SIGNUP", "$name trial=$days")
            b
        }
        return mine(me).first { it.id == id.toString() }
    }

    private fun Tx.createBusiness(by: UUID, name: String, city: String, status: String, source: String): UUID =
        one("INSERT INTO businesses(name, city, status, source, created_by) VALUES (?, ?, ?, ?, ?) RETURNING id", name, Validators.cleanName(city, 60), status, source, by) { it.uuid("id")!! }!!

    private fun Tx.addMember(business: UUID, account: UUID, role: String, by: UUID?) {
        update("""INSERT INTO business_members(business_id, account_id, role, added_by) VALUES (?, ?, ?, ?)
                  ON CONFLICT (business_id, account_id) DO UPDATE SET role = EXCLUDED.role WHERE business_members.role <> 'OWNER'""", business, account, role, by)
        // legacy per-outlet table keeps row-level security for every outlet the member can see
        update("""INSERT INTO outlet_members(outlet_id, account_id, role, added_by) SELECT o.id, ?, ?, ? FROM outlets o WHERE o.business_id = ?
                  ON CONFLICT (outlet_id, account_id) DO UPDATE SET role = EXCLUDED.role WHERE outlet_members.role <> 'OWNER'""", account, role, by, business)
    }

    private fun Tx.createOutlet(business: UUID, name: String, by: UUID, status: String, plan: String, expires: LocalDate?): UUID {
        val id = one("INSERT INTO outlets(name, created_by, business_id, status, plan, plan_expires) VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
            name, by, business, status, plan, expires) { it.uuid("id")!! }!!
        // every member who sees all outlets gets this one too (first: row-level security then lets the creator add the settings)
        update("""INSERT INTO outlet_members(outlet_id, account_id, role, added_by) SELECT ?, account_id, role, ? FROM business_members
                  WHERE business_id = ? AND all_outlets ON CONFLICT DO NOTHING""", id, by, business)
        update("INSERT INTO outlet_settings(outlet_id) VALUES (?)", id)
        return id
    }

    /** The owner also needs a staff profile (PIN) to bill on a counter; it is linked to their website account. */
    private fun Tx.ensureOwnerStaff(business: UUID, account: UUID, name: String) {
        if (one("SELECT 1 FROM staff WHERE business_id = ? AND account_id = ? AND active", business, account) { true } == true) return
        var n = name; var i = 2
        while (one("SELECT 1 FROM staff WHERE business_id = ? AND lower(name) = lower(?) AND active", business, n) { true } == true) n = "$name ${i++}"
        update("INSERT INTO staff(business_id, name, role, account_id) VALUES (?, ?, 'OWNER', ?)", business, n, account)
    }

    // ---------------------------------------------------------------- new outlet for an existing business

    suspend fun addOutlet(me: Me, business: UUID, r: NewOutletReq2, ip: String): String = db.tx(me.webScope) {
        requireBusiness(me, business, "OWNER")
        val name = Validators.cleanName(r.name, 80)
        if (name.length < 2) throw bad("Enter the outlet name.")
        if (long("SELECT COUNT(*) FROM outlets WHERE business_id = ?", business) >= 200) throw bad("Too many outlets. Contact your Account Manager.")
        if (one("SELECT 1 FROM outlets WHERE business_id = ? AND lower(name) = lower(?)", business, name) { true } == true) throw bad("An outlet with this name already exists.")
        val days = setting("trial_days", "14").toIntOrNull()?.coerceIn(1, 90) ?: 14
        val id = createOutlet(business, name, me.id, "TRIAL", "TRIAL", LocalDate.now(TimeUtil.INDIA).plusDays(days.toLong()))
        auditAs(Actor(accountId = me.id, businessId = business, outletId = id, ip = ip), "OUTLET_CREATE", name)
        id.toString()
    }

    // ---------------------------------------------------------------- outlet profile and settings

    suspend fun profile(me: Me, outlet: UUID): OutletProfile = db.tx(me.webScope) {
        requireOutlet(me, outlet)
        readProfile(outlet)
    }

    fun Tx.readProfile(outlet: UUID): OutletProfile = one("SELECT * FROM outlets WHERE id = ?", outlet) {
        OutletProfile(it.getString("name"), it.getString("address"), it.getString("phone"), it.getString("email"), it.getString("gstin"), it.getString("fssai"),
            it.getString("state_name"), it.getString("timezone"), it.getString("bill_footer"), it.getString("bill_prefix"), it.getLong("bill_start_no"),
            it.getString("tax_mode"), it.getBoolean("price_inclusive"), it.getBoolean("inter_state"), it.getInt("default_tax_bps"), it.getBoolean("round_off"),
            it.getString("upi_id"), it.getString("upi_name"), it.getBoolean("print_upi_qr"), it.getBoolean("setup_done"))
    } ?: throw notFound("Outlet not found.")

    suspend fun saveProfile(me: Me, outlet: UUID, p: OutletProfile, ip: String) = db.tx(me.webScope) {
        requireOutlet(me, outlet, "OWNER", "MANAGER")
        val name = Validators.cleanName(p.name, 80)
        if (name.length < 2) throw bad("Enter the outlet name.")
        val gstin = p.gstin.trim().uppercase()
        if (gstin.isNotEmpty() && !Validators.isValidGstin(gstin)) throw bad("The GSTIN is not valid. Check it on the GST certificate.")
        if (p.fssai.isNotBlank() && !Validators.isValidFssai(p.fssai)) throw bad("The FSSAI number has 14 digits.")
        if (p.phone.isNotBlank() && Phone.normalize(p.phone) == null) throw bad("Enter a valid 10-digit phone number.")
        if (p.upiId.isNotBlank() && !Validators.isValidUpiId(p.upiId)) throw bad("The UPI ID looks wrong (example: name@bank).")
        if (p.taxMode !in setOf("GST_REGULAR", "GST_COMPOSITION", "NO_GST")) throw bad("Choose how this outlet charges GST.")
        if (p.defaultTaxBps !in 0..2800) throw bad("Tax must be between 0% and 28%.")
        if (p.billStartNo !in 1..9_999_999) throw bad("The first bill number must be between 1 and 99,99,999.")
        if (!Regex("^[A-Za-z0-9/-]{0,8}$").matches(p.billPrefix)) throw bad("Bill prefix: up to 8 letters, numbers, / or -.")
        val zone = runCatching { java.time.ZoneId.of(p.timezone) }.getOrNull() ?: throw bad("Unknown time zone.")
        // the first bill number cannot change once this outlet has bills
        val old = readProfile(outlet)
        if (old.billStartNo != p.billStartNo && one("SELECT 1 FROM bills WHERE outlet_id = ? LIMIT 1", outlet) { true } == true)
            throw bad("The first bill number cannot change after billing has started.")
        update("""UPDATE outlets SET name = ?, address = ?, phone = ?, email = ?, gstin = ?, fssai = ?, state_name = ?, timezone = ?, bill_footer = ?, bill_prefix = ?,
                  bill_start_no = ?, tax_mode = ?, price_inclusive = ?, inter_state = ?, default_tax_bps = ?, round_off = ?, upi_id = ?, upi_name = ?, print_upi_qr = ?,
                  setup_done = setup_done OR ?, updated_at = now() WHERE id = ?""",
            name, p.address.trim().take(300), Phone.normalize(p.phone).orEmpty(), p.email.trim().take(120), gstin, p.fssai.trim(), p.stateName.trim().take(40), zone.id,
            p.billFooter.trim().take(200), p.billPrefix, p.billStartNo, p.taxMode, p.priceInclusive, p.interState, p.defaultTaxBps, p.roundOff,
            p.upiId.trim(), Validators.cleanName(p.upiName, 60), p.printUpiQr, p.setupDone, outlet)
        auditAs(Actor(accountId = me.id, outletId = outlet, ip = ip), "PROFILE_SAVE", "gstin=${gstin.isNotEmpty()} mode=${p.taxMode}")
    }

    suspend fun settings(me: Me, outlet: UUID): OutletSettingsDto = db.tx(me.webScope) { requireOutlet(me, outlet); readSettings(outlet) }

    fun Tx.readSettings(outlet: UUID): OutletSettingsDto = one("SELECT * FROM outlet_settings WHERE outlet_id = ?", outlet) {
        OutletSettingsDto(it.getString("parcel_charge_type"), it.getLong("parcel_charge_value"), it.getString("delivery_charge_type"), it.getLong("delivery_charge_value"),
            it.getInt("cashier_max_discount_bps"), it.getInt("idle_lock_minutes"), it.getBoolean("auto_print_kot"), it.getBoolean("auto_print_bill"),
            it.getInt("bill_copies"), it.getInt("kot_copies"), it.getBoolean("block_out_of_stock"), it.getBoolean("owner_only_void"), it.getInt("wallet_bonus_bps"),
            it.getLong("avg_bill_target"), it.getInt("discount_cap_bps"), it.getString("report_email"), it.getInt("offline_limit_hours"))
    } ?: OutletSettingsDto()

    suspend fun saveSettings(me: Me, outlet: UUID, s: OutletSettingsDto, ip: String) = db.tx(me.webScope) {
        requireOutlet(me, outlet, "OWNER", "MANAGER")
        val types = setOf("NONE", "FIXED", "PERCENT")
        if (s.parcelChargeType !in types || s.deliveryChargeType !in types) throw bad("Choose how the charge is worked out.")
        fun charge(t: String, v: Long, what: String) {
            if (t == "PERCENT" && v !in 0..5000) throw bad("$what must be 0% to 50%.")
            if (t == "FIXED" && v !in 0..1_000_000) throw bad("$what must be ₹0 to ₹10,000.")
        }
        charge(s.parcelChargeType, s.parcelChargeValue, "Parcel charge"); charge(s.deliveryChargeType, s.deliveryChargeValue, "Delivery charge")
        if (s.cashierMaxDiscountBps !in 0..10_000) throw bad("Cashier discount limit must be 0% to 100%.")
        if (s.idleLockMinutes !in 1..240) throw bad("Auto-lock must be 1 to 240 minutes.")
        if (s.billCopies !in 0..5 || s.kotCopies !in 0..5) throw bad("Copies must be 0 to 5.")
        if (s.walletBonusBps !in 0..5000) throw bad("Wallet bonus must be 0% to 50%.")
        if (s.avgBillTarget !in 0..100_000_000) throw bad("Average bill target is too large.")
        if (s.discountCapBps !in 0..10_000) throw bad("Discount alert level must be 0% to 100%.")
        if (s.offlineLimitHours !in 1..168) throw bad("Offline billing limit must be 1 to 168 hours.")
        if (s.reportEmail.isNotBlank() && !Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$").matches(s.reportEmail.trim())) throw bad("The report email looks wrong.")
        update("""INSERT INTO outlet_settings(outlet_id, parcel_charge_type, parcel_charge_value, delivery_charge_type, delivery_charge_value, cashier_max_discount_bps,
                  idle_lock_minutes, auto_print_kot, auto_print_bill, bill_copies, kot_copies, block_out_of_stock, owner_only_void, wallet_bonus_bps, avg_bill_target,
                  discount_cap_bps, report_email, offline_limit_hours, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now())
                  ON CONFLICT (outlet_id) DO UPDATE SET parcel_charge_type = EXCLUDED.parcel_charge_type, parcel_charge_value = EXCLUDED.parcel_charge_value,
                  delivery_charge_type = EXCLUDED.delivery_charge_type, delivery_charge_value = EXCLUDED.delivery_charge_value,
                  cashier_max_discount_bps = EXCLUDED.cashier_max_discount_bps, idle_lock_minutes = EXCLUDED.idle_lock_minutes, auto_print_kot = EXCLUDED.auto_print_kot,
                  auto_print_bill = EXCLUDED.auto_print_bill, bill_copies = EXCLUDED.bill_copies, kot_copies = EXCLUDED.kot_copies,
                  block_out_of_stock = EXCLUDED.block_out_of_stock, owner_only_void = EXCLUDED.owner_only_void, wallet_bonus_bps = EXCLUDED.wallet_bonus_bps,
                  avg_bill_target = EXCLUDED.avg_bill_target, discount_cap_bps = EXCLUDED.discount_cap_bps, report_email = EXCLUDED.report_email,
                  offline_limit_hours = EXCLUDED.offline_limit_hours, updated_at = now()""",
            outlet, s.parcelChargeType, s.parcelChargeValue, s.deliveryChargeType, s.deliveryChargeValue, s.cashierMaxDiscountBps, s.idleLockMinutes, s.autoPrintKot,
            s.autoPrintBill, s.billCopies, s.kotCopies, s.blockOutOfStock, s.ownerOnlyVoid, s.walletBonusBps, s.avgBillTarget, s.discountCapBps, s.reportEmail.trim(),
            s.offlineLimitHours)
        auditAs(Actor(accountId = me.id, outletId = outlet, ip = ip), "SETTINGS_SAVE", "")
    }

    // ---------------------------------------------------------------- business members (website people)

    suspend fun members(me: Me, business: UUID): List<BizMemberDto> = db.tx(me.webScope) {
        requireBusiness(me, business)
        query("""SELECT a.id, a.phone, a.name, m.role, m.all_outlets FROM business_members m JOIN accounts a ON a.id = m.account_id
                 WHERE m.business_id = ? ORDER BY m.role, a.name""", business) { listOf(it.uuid("id")!!, it.getString("phone"), it.getString("name"), it.getString("role"), it.getBoolean("all_outlets")) }
            .map { r ->
                val outlets = if (r[4] as Boolean) emptyList() else query("SELECT om.outlet_id FROM outlet_members om JOIN outlets o ON o.id = om.outlet_id WHERE om.account_id = ? AND o.business_id = ?", r[0], business) { it.uuid("outlet_id").toString() }
                BizMemberDto(r[1] as String, r[2] as String, r[3] as String, r[4] as Boolean, outlets)
            }
    }

    suspend fun saveMember(me: Me, business: UUID, r: BizMemberReq, ip: String) = db.tx(me.webScope) {
        requireBusiness(me, business, "OWNER")
        val phone = Phone.normalize(r.phone) ?: throw bad("Enter a valid 10-digit mobile number.")
        if (r.role !in setOf("MANAGER", "ACCOUNTANT")) throw bad("Choose Manager or Accountant.")
        val outlets = r.outlets.map { runCatching { UUID.fromString(it) }.getOrNull() ?: throw bad("Unknown outlet.") }
        if (!r.allOutlets && outlets.isEmpty()) throw bad("Choose at least one outlet.")
        outlets.forEach { o -> if (one("SELECT 1 FROM outlets WHERE id = ? AND business_id = ?", o, business) { true } != true) throw bad("Unknown outlet.") }
        val acc = one("SELECT id FROM accounts WHERE phone = ?", phone) { it.uuid("id")!! }
            ?: one("INSERT INTO accounts(phone, name) VALUES (?, ?) RETURNING id", phone, Validators.cleanName(r.name)) { it.uuid("id")!! }!!
        if (one("SELECT role FROM business_members WHERE business_id = ? AND account_id = ?", business, acc) { it.getString(1) } == "OWNER") throw bad("This person is the owner.")
        update("""INSERT INTO business_members(business_id, account_id, role, all_outlets, added_by) VALUES (?, ?, ?, ?, ?)
                  ON CONFLICT (business_id, account_id) DO UPDATE SET role = EXCLUDED.role, all_outlets = EXCLUDED.all_outlets""", business, acc, r.role, r.allOutlets, me.id)
        update("DELETE FROM outlet_members om USING outlets o WHERE om.outlet_id = o.id AND o.business_id = ? AND om.account_id = ?", business, acc)
        val list = if (r.allOutlets) query("SELECT id FROM outlets WHERE business_id = ?", business) { it.uuid("id")!! } else outlets
        list.forEach { update("INSERT INTO outlet_members(outlet_id, account_id, role, added_by) VALUES (?, ?, ?, ?)", it, acc, r.role, me.id) }
        update("INSERT INTO invites(business_id, phone, role, invited_by) VALUES (?, ?, ?, ?)", business, phone, r.role, me.phone)
        auditAs(Actor(accountId = me.id, businessId = business, ip = ip), "MEMBER_SAVE", "${Phone.mask(phone)} ${r.role} all=${r.allOutlets}")
    }

    suspend fun removeMember(me: Me, business: UUID, phoneRaw: String, ip: String) = db.tx(me.webScope) {
        requireBusiness(me, business, "OWNER")
        val phone = Phone.normalize(phoneRaw) ?: throw bad("Enter a valid 10-digit mobile number.")
        val acc = one("SELECT a.id FROM accounts a JOIN business_members m ON m.account_id = a.id WHERE a.phone = ? AND m.business_id = ? AND m.role <> 'OWNER'", phone, business) { it.uuid("id")!! }
            ?: throw notFound("Person not found.")
        update("DELETE FROM outlet_members om USING outlets o WHERE om.outlet_id = o.id AND o.business_id = ? AND om.account_id = ?", business, acc)
        update("DELETE FROM business_members WHERE business_id = ? AND account_id = ?", business, acc)
        auditAs(Actor(accountId = me.id, businessId = business, ip = ip), "MEMBER_REMOVE", Phone.mask(phone))
        with(LiveHub) { cutOffAccount(acc) }
        Unit
    }

    // ---------------------------------------------------------------- the restaurant's colour (owner picks; the server derives the shades)

    private fun Tx.themeOf(business: UUID): ThemeDto =
        one("SELECT theme_primary, theme_updated_at FROM businesses WHERE id = ?", business) { Theme.dto(it.getString(1), it.millis("theme_updated_at")) }
            ?: throw notFound("Business not found.")

    /** The colour settings: any member may look (the screens use it), only the owner changes it. */
    suspend fun theme(me: Me, business: UUID): ThemeDto = db.tx(me.webScope) { requireBusiness(me, business); themeOf(business) }

    /** What a colour would look like, without saving it (the Colours screen asks as the owner moves the picker). */
    suspend fun themePreview(me: Me, business: UUID, r: ThemeReq): ThemeDto = db.tx(me.webScope) {
        requireBusiness(me, business, "OWNER")
        Theme.dto(Theme.valid(r.primary) ?: throw bad("Choose a colour like #8B55FF."), null)
    }

    /** Saves the owner's colour ([r] null = back to the DineX default), audits it and tells every screen of every outlet. */
    suspend fun setTheme(me: Me, business: UUID, r: ThemeReq?, ip: String): ThemeDto = db.tx(me.webScope) {
        requireBusiness(me, business, "OWNER")
        val pick = r?.let { Theme.valid(it.primary) ?: throw bad("Choose a colour like #8B55FF.") }
        update("UPDATE businesses SET theme_primary = ?, theme_updated_at = now() WHERE id = ?", pick, business)
        auditAs(Actor(accountId = me.id, businessId = business, ip = ip), if (pick == null) "THEME_RESET" else "THEME_SET", pick ?: "default")
        // Live.publish is per outlet, so every outlet of the business is told
        query("SELECT id FROM outlets WHERE business_id = ?", business) { it.uuid("id")!! }.forEach { notify(it, "theme") }
        themeOf(business)
    }

    // ---------------------------------------------------------------- Tellex super admin

    private fun requireAdmin(me: Me) { if (!me.admin) throw denied() }

    suspend fun adminCreate(me: Me, r: NewBusinessReq, ip: String): String {
        requireAdmin(me)
        val name = Validators.cleanName(r.name, 80)
        if (name.length < 2) throw bad("Enter the restaurant name.")
        val phone = Phone.normalize(r.ownerPhone) ?: throw bad("Enter the owner's 10-digit mobile number.")
        val expires = r.planExpires?.takeIf { it.isNotBlank() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() ?: throw bad("Date must be YYYY-MM-DD.") }
        return db.tx(Scope.SYSTEM) {
            val acc = one("SELECT id FROM accounts WHERE phone = ?", phone) { it.uuid("id")!! }
                ?: one("INSERT INTO accounts(phone, name) VALUES (?, ?) RETURNING id", phone, Validators.cleanName(r.ownerName)) { it.uuid("id")!! }!!
            val b = createBusiness(me.id, name, r.city, "ACTIVE", "ADMIN")
            addMember(b, acc, "OWNER", me.id)
            val days = setting("trial_days", "14").toLongOrNull() ?: 14
            val plan = r.plan.trim().take(30)
            createOutlet(b, Validators.cleanName(r.outletName.ifBlank { r.name }, 80), me.id, if (plan.isEmpty() || plan == "TRIAL") "TRIAL" else "ACTIVE",
                plan.ifEmpty { "TRIAL" }, expires ?: LocalDate.now(TimeUtil.INDIA).plusDays(days))
            ensureOwnerStaff(b, acc, Validators.cleanName(r.ownerName).ifEmpty { "Owner" })
            update("INSERT INTO invites(business_id, phone, role, invited_by) VALUES (?, ?, 'OWNER', ?)", b, phone, me.phone)
            auditAs(Actor(accountId = me.id, businessId = b, ip = ip), "ADMIN_BUSINESS_CREATE", "$name owner=${Phone.mask(phone)}")
            b.toString()
        }
    }

    suspend fun adminList(me: Me, status: String?): List<AdminBusiness> {
        requireAdmin(me)
        return db.tx(Scope.SYSTEM) {
            val bs = query("""SELECT b.id, b.name, b.city, b.status, b.source, b.created_at, b.note,
                                     (SELECT a.phone FROM business_members m JOIN accounts a ON a.id = m.account_id WHERE m.business_id = b.id AND m.role = 'OWNER' LIMIT 1) AS phone,
                                     (SELECT a.name FROM business_members m JOIN accounts a ON a.id = m.account_id WHERE m.business_id = b.id AND m.role = 'OWNER' LIMIT 1) AS oname
                              FROM businesses b WHERE (? = '' OR b.status = ?) ORDER BY b.created_at DESC LIMIT 2000""", status.orEmpty(), status.orEmpty()) {
                listOf(it.uuid("id")!!, it.getString("name"), it.getString("city"), it.getString("status"), it.getString("source"), it.getTimestamp("created_at").time,
                    it.getString("note"), it.getString("phone").orEmpty(), it.getString("oname").orEmpty())
            }
            bs.map { b ->
                val outlets = query("""SELECT o.id, o.name, o.status, o.plan, o.plan_expires, o.addons, o.note, o.max_devices, o.ai_monthly_cap,
                                              (SELECT COUNT(*) FROM devices d WHERE d.outlet_id = o.id AND d.revoked_at IS NULL) AS devices,
                                              (SELECT MAX(d.last_seen) FROM devices d WHERE d.outlet_id = o.id AND d.revoked_at IS NULL) AS last_seen,
                                              COALESCE((SELECT u.messages FROM ai_usage u WHERE u.outlet_id = o.id AND u.month = date_trunc('month', now() AT TIME ZONE 'Asia/Kolkata')::date), 0) AS ai_used
                                       FROM outlets o WHERE o.business_id = ? ORDER BY o.created_at""", b[0]) {
                    AdminOutletRow(it.uuid("id").toString(), it.getString("name"), it.getString("status"), it.getString("plan"), it.getDate("plan_expires")?.toString(),
                        it.getString("addons"), it.getString("note"), it.getInt("devices"), it.millis("last_seen"), it.getInt("max_devices"), it.getInt("ai_monthly_cap"), it.getInt("ai_used"))
                }
                AdminBusiness(b[0].toString(), b[1] as String, b[2] as String, b[3] as String, b[4] as String, b[7] as String, b[8] as String, b[5] as Long, b[6] as String, outlets)
            }
        }
    }

    suspend fun adminSetStatus(me: Me, business: UUID, r: BusinessStatusReq, ip: String) {
        requireAdmin(me)
        if (r.status !in setOf("ACTIVE", "STOPPED", "PENDING")) throw bad("Choose Active, Stopped or Pending.")
        db.tx(Scope.SYSTEM) {
            if (update("UPDATE businesses SET status = ?, note = CASE WHEN ? = '' THEN note ELSE ? END, reviewed_by = ?, reviewed_at = now() WHERE id = ?",
                    r.status, r.note.trim(), r.note.trim().take(500), me.phone, business) == 0) throw notFound()
            if (r.status == "STOPPED") {
                // nobody keeps working on a stopped account: end every staff session of its devices
                update("""UPDATE staff_sessions SET revoked = true WHERE NOT revoked AND outlet_id IN (SELECT id FROM outlets WHERE business_id = ?)""", business)
            }
            auditAs(Actor(accountId = me.id, businessId = business, ip = ip), "ADMIN_BUSINESS_STATUS", "${r.status} ${r.note.take(200)}")
        }
    }

    suspend fun adminSetOutlet(me: Me, outlet: UUID, r: OutletPlanReq, ip: String) {
        requireAdmin(me)
        r.status?.let { if (it !in setOf("TRIAL", "ACTIVE", "SUSPENDED")) throw bad("Choose Trial, Active or Suspended.") }
        val expires = r.planExpires?.let { if (it.isBlank()) null else runCatching { LocalDate.parse(it) }.getOrNull() ?: throw bad("Date must be YYYY-MM-DD.") }
        val addons = r.addons?.split(',')?.map { it.trim().uppercase() }?.filter { it.isNotEmpty() }
        if (addons != null && addons.any { !Regex("^[A-Z_]{2,20}$").matches(it) }) throw bad("Add-ons are words like AI, RECON, ONLINE, separated by commas.")
        if (r.maxDevices != null && r.maxDevices !in 1..200) throw bad("Devices must be 1 to 200.")
        if (r.aiMonthlyCap != null && r.aiMonthlyCap !in 0..100_000) throw bad("AI questions per month must be 0 to 1,00,000.")
        db.tx(Scope.SYSTEM) {
            if (one("SELECT 1 FROM outlets WHERE id = ?", outlet) { true } != true) throw notFound()
            r.status?.let { update("UPDATE outlets SET status = ? WHERE id = ?", it, outlet) }
            r.plan?.let { update("UPDATE outlets SET plan = ? WHERE id = ?", it.trim().take(30), outlet) }
            if (r.planExpires != null) update("UPDATE outlets SET plan_expires = ? WHERE id = ?", expires, outlet)
            addons?.let { update("UPDATE outlets SET addons = ? WHERE id = ?", it.joinToString(","), outlet) }
            r.maxDevices?.let { update("UPDATE outlets SET max_devices = ? WHERE id = ?", it, outlet) }
            r.aiMonthlyCap?.let { update("UPDATE outlets SET ai_monthly_cap = ? WHERE id = ?", it, outlet) }
            r.note?.let { update("UPDATE outlets SET note = ? WHERE id = ?", it.take(500), outlet) }
            audit(me.id, outlet, "ADMIN_OUTLET_SET", listOfNotNull(r.status?.let { "status=$it" }, r.plan?.let { "plan=$it" }, r.planExpires?.let { "expires=$expires" },
                addons?.let { "addons=${it.joinToString(",")}" }, r.maxDevices?.let { "maxDevices=$it" }, r.aiMonthlyCap?.let { "aiCap=$it" }).joinToString(" "), ip)
        }
    }

    suspend fun admins(me: Me): List<PlatformAdminDto> {
        requireAdmin(me)
        val rows = db.tx(Scope.SYSTEM) { query("SELECT phone, name FROM platform_admins WHERE active ORDER BY name") { PlatformAdminDto(it.getString(1), it.getString(2), false) } }
        return cfg.adminPhones.filter { p -> rows.none { it.phone == p } }.map { PlatformAdminDto(it, "", true) } + rows
    }

    suspend fun addAdmin(me: Me, r: PlatformAdminReq, ip: String) {
        requireAdmin(me)
        val phone = Phone.normalize(r.phone) ?: throw bad("Enter a valid 10-digit mobile number.")
        db.tx(Scope.SYSTEM) {
            update("""INSERT INTO platform_admins(phone, name, added_by) VALUES (?, ?, ?) ON CONFLICT (phone) DO UPDATE SET active = true, name = EXCLUDED.name""",
                phone, Validators.cleanName(r.name), me.phone)
            audit(me.id, null, "ADMIN_ADD", Phone.mask(phone), ip)
        }
    }

    suspend fun removeAdmin(me: Me, phoneRaw: String, ip: String) {
        requireAdmin(me)
        val phone = Phone.normalize(phoneRaw) ?: throw bad("Enter a valid 10-digit mobile number.")
        if (phone == me.phone) throw bad("You cannot remove yourself.")
        if (phone in cfg.adminPhones) throw bad("This admin is set on the server (TELLEX_ADMIN_PHONES) and cannot be removed here.")
        db.tx(Scope.SYSTEM) {
            if (update("UPDATE platform_admins SET active = false WHERE phone = ? AND active", phone) == 0) throw notFound("Admin not found.")
            audit(me.id, null, "ADMIN_REMOVE", Phone.mask(phone), ip)
        }
    }

    suspend fun platformSettings(me: Me): PlatformSettingsDto {
        requireAdmin(me)
        return db.tx(Scope.SYSTEM) { PlatformSettingsDto(setting("signup_enabled", "true") == "true", setting("trial_days", "14").toIntOrNull() ?: 14) }
    }

    suspend fun savePlatformSettings(me: Me, r: PlatformSettingsDto, ip: String) {
        requireAdmin(me)
        if (r.trialDays !in 1..90) throw bad("Trial must be 1 to 90 days.")
        db.tx(Scope.SYSTEM) {
            update("INSERT INTO platform_settings(key, value) VALUES ('signup_enabled', ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value, updated_at = now()", r.signupEnabled.toString())
            update("INSERT INTO platform_settings(key, value) VALUES ('trial_days', ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value, updated_at = now()", r.trialDays.toString())
            audit(me.id, null, "PLATFORM_SETTINGS", "signup=${r.signupEnabled} trial=${r.trialDays}", ip)
        }
    }
}
