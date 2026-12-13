package com.tellex.cloud

import com.tellex.pos.cloudproto.*
import com.tellex.pos.core.Perm
import com.tellex.pos.core.Permissions
import com.tellex.pos.core.PinHasher
import com.tellex.pos.core.Role
import com.tellex.pos.core.Validators
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.UUID

/** A registered device of one outlet (counter, waiter phone, kitchen screen, print helper, browser POS). */
data class Dev(val id: UUID, val outletId: UUID, val businessId: UUID, val kind: String, val label: String, val name: String) {
    val scope get() = Scope(outletId = outletId, businessId = businessId)
}

/** A staff member signed in with their PIN on [dev]. */
data class StaffCtx(val dev: Dev, val staffId: UUID, val name: String, val role: Role, val ownerOnlyVoid: Boolean, val ip: String) {
    val scope get() = dev.scope
    fun has(p: Perm) = Permissions.has(role, p, ownerOnlyVoid)
    val actor get() = Actor(staffId = staffId, deviceId = dev.id, businessId = dev.businessId, outletId = dev.outletId, name = name, ip = ip)
    fun require(p: Perm) { if (!has(p)) throw denied("${p.label.en}: your role cannot do this.") }
}

/**
 * Device registration (one-time codes made in the website), device authentication, staff PIN sign-in on a device,
 * staff sessions with idle timeout, manager approvals, and the website's staff and device lists.
 */
class Devices(private val db: Db, private val cfg: CloudConfig, private val tenancy: Tenancy) {
    companion object {
        const val DEVICE_COOKIE = "dx_dev"
        const val STAFF_COOKIE = "dx_staff"
        /** The cookie names before the DineX rename; a browser counter registered earlier still carries them. */
        const val LEGACY_DEVICE_COOKIE = "tlx_dev"
        const val LEGACY_STAFF_COOKIE = "tlx_staff"
        const val STAFF_HEADER = "X-Staff-Session"
        const val CODE_MINUTES = 10L
        /** Unused registration codes one person may have open at an outlet at the same time. */
        const val OPEN_CODES = 5
        const val MAX_PIN_TRIES = 5
        private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        fun lockMillis(failed: Int): Long = (30_000L shl (failed - MAX_PIN_TRIES).coerceIn(0, 6)).coerceAtMost(30 * 60_000L)
        fun pinLength(role: Role) = if (role == Role.OWNER) 6 else 4
    }

    /** Called when a device is revoked or a staff session ends, so live connections close at once. */
    var onRevoke: (deviceId: UUID) -> Unit = {}

    private val rnd = SecureRandom()
    private fun hash(s: String) = Secrets.sha256(cfg.pepper + ":" + s)
    private fun newCode() = String(CharArray(8) { ALPHABET[rnd.nextInt(ALPHABET.length)] })
    private fun cleanCode(raw: String) = raw.uppercase().filter { it in ALPHABET }

    // ---------------------------------------------------------------- website: make a registration code

    suspend fun createCode(me: Me, outlet: UUID, r: DeviceCodeReq, ip: String): DeviceCodeRes {
        if (r.kind !in DeviceKinds.ALL) throw bad("Choose what this device is for.")
        val code = newCode()
        val expires = System.currentTimeMillis() + CODE_MINUTES * 60_000
        db.tx(me.webScope) {
            with(tenancy) {
                requireOutlet(me, outlet, "OWNER", "MANAGER")
                outletState(outlet).reason?.let { throw bad(it) }
            }
            // several devices are often set up together (counter, waiter phones, kitchen screen), so a few codes may be
            // open at once; beyond OPEN_CODES the oldest unused ones stop working. Each code works once, for 10 minutes.
            update("""UPDATE device_codes SET expires_at = now() WHERE id IN (
                          SELECT id FROM device_codes WHERE outlet_id = ? AND used_at IS NULL AND expires_at > now() AND created_by = ?
                          ORDER BY created_at DESC OFFSET ?)""", outlet, me.id, OPEN_CODES - 1)
            update("INSERT INTO device_codes(outlet_id, code_hash, kind, name, created_by, expires_at) VALUES (?, ?, ?, ?, ?, ?)",
                outlet, hash("code:$code"), r.kind, Validators.cleanName(r.name, 40), me.id, java.time.Instant.ofEpochMilli(expires))
            auditAs(Actor(accountId = me.id, outletId = outlet, ip = ip), "DEVICE_CODE", r.kind)
        }
        val server = URLEncoder.encode(cfg.publicUrl, Charsets.UTF_8)
        val shown = code.take(4) + "-" + code.drop(4)
        return DeviceCodeRes(shown, "dinex://register?server=$server&code=$code", "${cfg.webUrl}/pos/register?code=$code", expires, r.kind)
    }

    // ---------------------------------------------------------------- device: trade the code for a device token

    suspend fun register(r: DeviceRegisterReq, ip: String): DeviceRegisterRes {
        val code = cleanCode(r.code)
        if (code.length != 8) throw bad("Enter the 8-character code shown in the website.", "BAD_CODE")
        val token = Secrets.token()
        return db.tx(Scope.SYSTEM) {
            val c = one("""SELECT id, outlet_id, kind, name, created_by FROM device_codes WHERE code_hash = ? AND used_at IS NULL AND expires_at > now() FOR UPDATE""", hash("code:$code")) {
                listOf(it.getLong("id"), it.uuid("outlet_id")!!, it.getString("kind"), it.getString("name"), it.uuid("created_by"))
            } ?: throw ApiError(HttpStatusCode.Unauthorized, "CODE_INVALID", "This code is wrong or has expired. Make a new one in the website.")
            val outlet = c[1] as UUID; val kind = c[2] as String
            val st = with(tenancy) { outletState(outlet) }
            st.reason?.let { throw denied(it) }
            val max = one("SELECT max_devices FROM outlets WHERE id = ?", outlet) { it.getInt(1) } ?: 15
            if (long("SELECT COUNT(*) FROM devices WHERE outlet_id = ? AND revoked_at IS NULL AND kind <> 'MAIN'", outlet) >= max)
                throw denied("This outlet already has $max devices. Remove an old one in the website, or contact your Account Manager.")
            // next free short label for the kind: C1, C2 … (names the device's offline bill series)
            val prefix = DeviceKinds.prefix(kind)
            val used = query("SELECT label FROM devices WHERE outlet_id = ? AND label LIKE ? ", outlet, "$prefix%") { it.getString(1) }.toSet()
            val label = (1..999).map { "$prefix$it" }.first { it !in used }
            val name = Validators.cleanName(r.name.ifBlank { c[3] as String }.ifBlank { label }, 40)
            val id = one("""INSERT INTO devices(outlet_id, token_hash, name, app_version, registered_by, last_ip, kind, label, platform, last_seen)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, now()) RETURNING id""",
                outlet, hash("device:$token"), name, r.appVersion.take(20), c[4], ip.take(60), kind, label, r.platform.take(40)) { it.uuid("id")!! }!!
            update("UPDATE device_codes SET used_at = now(), device_id = ? WHERE id = ?", id, c[0])
            auditAs(Actor(deviceId = id, businessId = st.businessId, outletId = outlet, ip = ip), "DEVICE_REGISTER", "$kind $label $name")
            val bname = one("SELECT name FROM businesses WHERE id = ?", st.businessId) { it.getString(1) }.orEmpty()
            DeviceRegisterRes(id.toString(), token, kind, label, outlet.toString(), st.name, st.businessId.toString(), bname, cfg.publicUrl)
        }
    }

    // ---------------------------------------------------------------- authentication of device calls

    private fun deviceToken(call: ApplicationCall): String? =
        call.request.header(HttpHeaders.Authorization)?.takeIf { it.startsWith("Device ") }?.removePrefix("Device ")?.trim()
            ?: call.request.cookieOr(DEVICE_COOKIE, LEGACY_DEVICE_COOKIE)?.also { checkBrowser(call) }

    /** Cookie calls (browser POS) must carry X-DineX (or the older X-Tellex) and come from an allowed website. */
    private fun checkBrowser(call: ApplicationCall) {
        val m = call.request.httpMethod.value
        if (m == "GET" || m == "HEAD") return
        if (call.request.dxHeader() != "1") throw denied("Blocked for safety. Reload the page.")
        val origin = call.request.header(HttpHeaders.Origin)?.trimEnd('/')?.lowercase() ?: return
        val host = call.request.header(HttpHeaders.Host)?.lowercase()
        if (origin !in cfg.allowedOrigins && origin.substringAfter("://") != host) throw denied("Blocked for safety. Reload the page.")
    }

    /** The registered device making this call (any kind, not revoked). */
    suspend fun device(call: ApplicationCall, ip: String): Dev = deviceByToken(deviceToken(call) ?: throw unauth("This device is not registered."), ip)

    suspend fun deviceByToken(token: String, ip: String): Dev {
        if (token.length !in 20..100) throw unauth("This device is not registered.")
        return db.tx(Scope.SYSTEM) {
            one("""SELECT d.id, d.outlet_id, o.business_id, d.kind, d.label, d.name, d.revoked_at IS NULL AS active,
                          d.last_seen IS NULL OR d.last_seen < now() - interval '30 seconds' AS stale
                   FROM devices d JOIN outlets o ON o.id = d.outlet_id WHERE d.token_hash = ?""", hash("device:$token")) {
                if (!it.getBoolean("active")) null else Triple(Dev(it.uuid("id")!!, it.uuid("outlet_id")!!, it.uuid("business_id")!!, it.getString("kind"), it.getString("label"), it.getString("name")), it.getBoolean("stale"), Unit)
            }?.also { (d, stale) -> if (stale) update("UPDATE devices SET last_seen = now(), last_ip = ? WHERE id = ?", ip.take(60), d.id) }?.first
        } ?: throw ApiError(HttpStatusCode.Unauthorized, "DEVICE_REVOKED", "This device was removed. Register it again from the website.")
    }

    /** Device whose kind is one of [kinds]. */
    suspend fun device(call: ApplicationCall, ip: String, vararg kinds: String): Dev {
        val d = device(call, ip)
        if (kinds.isNotEmpty() && d.kind !in kinds) throw denied("This device cannot do that.")
        return d
    }

    /** A staff member signed in on a registered device; refreshes the idle timer. */
    suspend fun staff(call: ApplicationCall, ip: String): StaffCtx {
        val dev = device(call, ip)
        val token = call.request.header(STAFF_HEADER) ?: call.request.cookieOr(STAFF_COOKIE, LEGACY_STAFF_COOKIE) ?: throw ApiError(HttpStatusCode.Unauthorized, "STAFF_LOGIN", "Please sign in with your PIN.")
        if (token.length !in 20..100) throw ApiError(HttpStatusCode.Unauthorized, "STAFF_LOGIN", "Please sign in with your PIN.")
        return db.tx(Scope.SYSTEM) {
            val row = one("""SELECT s.staff_id, s.last_active, s.idle_minutes, s.last_active < now() - make_interval(mins => s.idle_minutes) AS idle,
                                    s.last_active < now() - interval '30 seconds' AS stale, st.name, st.role, st.active, os.owner_only_void
                             FROM staff_sessions s JOIN staff st ON st.id = s.staff_id LEFT JOIN outlet_settings os ON os.outlet_id = s.outlet_id
                             WHERE s.token_hash = ? AND s.device_id = ? AND NOT s.revoked
                               AND (st.all_outlets OR EXISTS (SELECT 1 FROM staff_outlets so WHERE so.staff_id = st.id AND so.outlet_id = s.outlet_id))""", hash("staff:$token"), dev.id) {
                listOf(it.uuid("staff_id")!!, it.getBoolean("idle"), it.getBoolean("stale"), it.getString("name"), it.getString("role"), it.getBoolean("active"), it.getObject("owner_only_void") as Boolean? ?: true)
            } ?: throw ApiError(HttpStatusCode.Unauthorized, "STAFF_LOGIN", "Please sign in with your PIN.")
            if (row[1] as Boolean || !(row[5] as Boolean)) {
                update("UPDATE staff_sessions SET revoked = true WHERE token_hash = ?", hash("staff:$token"))
                throw ApiError(HttpStatusCode.Unauthorized, "STAFF_LOGIN", "Locked after no use. Please sign in again.")
            }
            if (row[2] as Boolean) update("UPDATE staff_sessions SET last_active = now() WHERE token_hash = ?", hash("staff:$token"))
            StaffCtx(dev, row[0] as UUID, row[3] as String, Role.valueOf(row[4] as String), row[6] as Boolean, ip)
        }
    }

    // ---------------------------------------------------------------- device hello

    suspend fun hello(dev: Dev, staff: StaffCtx?): DeviceHelloV2 = db.tx(dev.scope) {
        val st = with(tenancy) { outletState(dev.outletId) }
        val o = one("SELECT o.plan, o.plan_expires, o.addons, o.status, b.name AS bname, b.theme_primary FROM outlets o JOIN businesses b ON b.id = o.business_id WHERE o.id = ?", dev.outletId) {
            listOf(it.getString("plan"), it.getDate("plan_expires")?.toString(), it.getString("addons"), it.getString("status"), it.getString("bname"), it.getString("theme_primary"))
        }!!
        val s = with(tenancy) { readSettings(dev.outletId) }
        val ent = Entitlement(st.usable, st.reason.orEmpty(), o[3] as String, o[0] as String, o[1] as String?, (o[2] as String).split(',').map(String::trim).filter(String::isNotEmpty))
        DeviceHelloV2(dev.id.toString(), dev.kind, dev.label, dev.name, dev.outletId.toString(), st.name, dev.businessId.toString(), o[4] as String, ent,
            System.currentTimeMillis(), cfg.publicUrl, st.zone, s.idleLockMinutes, s.offlineLimitHours,
            staff?.let { StaffBrief(it.staffId.toString(), it.name, it.role.name) }, staff?.let { c -> Perm.entries.filter { c.has(it) }.map { it.name } }.orEmpty(),
            Theme.tokensFor(o[5] as String?))
    }

    /** A counter's count of offline bills not uploaded yet (shown in the website and when closing the day). */
    suspend fun setPending(dev: Dev, pending: Int) {
        if (dev.kind != DeviceKinds.COUNTER) return
        db.tx(dev.scope) { update("UPDATE devices SET pending_offline = ? WHERE id = ? AND pending_offline <> ?", pending.coerceIn(0, 100_000), dev.id, pending.coerceIn(0, 100_000)) }
    }

    // ---------------------------------------------------------------- staff PIN sign-in on a device

    /** Staff who may sign in on this device's outlet. */
    suspend fun staffList(dev: Dev): List<StaffBrief> {
        if (dev.kind !in DeviceKinds.STAFF_LOGIN) return emptyList()
        return db.tx(dev.scope) {
            query("""SELECT id, name, role FROM staff WHERE business_id = ? AND active AND pin_hash <> ''
                     AND (all_outlets OR id IN (SELECT staff_id FROM staff_outlets WHERE outlet_id = ?))
                     ORDER BY CASE role WHEN 'OWNER' THEN 0 WHEN 'ADMIN' THEN 1 WHEN 'CASHIER' THEN 2 ELSE 3 END, name""", dev.businessId, dev.outletId) {
                StaffBrief(it.uuid("id").toString(), it.getString("name"), it.getString("role"))
            }
        }
    }

    private sealed interface PinCheck {
        data class Ok(val name: String, val role: Role) : PinCheck
        data class Wrong(val left: Int) : PinCheck
        data class Locked(val until: Long) : PinCheck
    }

    /** Checks a PIN with the same lockout as the tablet: 5 wrong tries lock 30 s, doubling up to 30 min. Commits on its own. */
    private suspend fun checkPin(dev: Dev, staffId: UUID, pin: String): PinCheck {
        if (!pin.all { it.isDigit() } || pin.length !in 4..8) return PinCheck.Wrong(MAX_PIN_TRIES)
        return db.tx(dev.scope) {
            if (long("SELECT COUNT(*) FROM pin_failures WHERE device_id = ? AND at > now() - interval '15 minutes'", dev.id) >= 30)
                throw ApiError(HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many wrong PINs on this device. Wait 15 minutes.")
            val u = one("""SELECT name, role, pin_hash, pin_salt, failed_attempts, locked_until, EXTRACT(EPOCH FROM locked_until) * 1000 AS lu FROM staff
                           WHERE id = ? AND business_id = ? AND active AND (all_outlets OR id IN (SELECT staff_id FROM staff_outlets WHERE outlet_id = ?)) FOR UPDATE""",
                staffId, dev.businessId, dev.outletId) { listOf(it.getString("name"), it.getString("role"), it.getString("pin_hash"), it.getString("pin_salt"), it.getInt("failed_attempts"), it.getObject("lu")?.let { v -> (v as Number).toLong() }) }
                ?: throw notFound("Staff member not found.")
            val now = System.currentTimeMillis()
            val lockedUntil = u[5] as Long?
            if (lockedUntil != null && lockedUntil > now) return@tx PinCheck.Locked(lockedUntil)
            if ((u[2] as String).isEmpty()) throw bad("${u[0]}'s PIN is not set. Ask the owner to set it in the website (Staff).")
            if (PinHasher.verify(pin, u[2] as String, u[3] as String)) {
                update("UPDATE staff SET failed_attempts = 0, locked_until = NULL WHERE id = ?", staffId)
                PinCheck.Ok(u[0] as String, Role.valueOf(u[1] as String))
            } else {
                val failed = (u[4] as Int) + 1
                update("INSERT INTO pin_failures(device_id) VALUES (?)", dev.id)
                if (failed >= MAX_PIN_TRIES) {
                    val until = now + lockMillis(failed)
                    update("UPDATE staff SET failed_attempts = ?, locked_until = ? WHERE id = ?", failed, java.time.Instant.ofEpochMilli(until), staffId)
                    auditAs(Actor(staffId = staffId, deviceId = dev.id, businessId = dev.businessId, outletId = dev.outletId), "LOGIN_LOCKED", "failed=$failed")
                    PinCheck.Locked(until)
                } else {
                    update("UPDATE staff SET failed_attempts = ? WHERE id = ?", failed, staffId)
                    PinCheck.Wrong(MAX_PIN_TRIES - failed)
                }
            }
        }
    }

    private fun pinError(r: PinCheck): ApiError = when (r) {
        is PinCheck.Locked -> ApiError(HttpStatusCode.Locked, "LOCKED", "Too many wrong PINs. Try again after ${((r.until - System.currentTimeMillis()) / 1000).coerceAtLeast(1)} seconds.")
        is PinCheck.Wrong -> ApiError(HttpStatusCode.Unauthorized, "WRONG_PIN", if (r.left <= 0) "Wrong PIN." else "Wrong PIN. ${r.left} tries left.")
        is PinCheck.Ok -> error("not an error")
    }

    suspend fun login(dev: Dev, r: StaffLoginReq, ip: String): StaffLoginRes {
        if (dev.kind !in DeviceKinds.STAFF_LOGIN) throw denied("Nobody signs in on this device.")
        val staffId = runCatching { UUID.fromString(r.staffId) }.getOrNull() ?: throw notFound("Staff member not found.")
        val ok = when (val c = checkPin(dev, staffId, r.pin)) { is PinCheck.Ok -> c; else -> throw pinError(c) }
        val token = Secrets.token()
        return db.tx(dev.scope) {
            val st = with(tenancy) { outletState(dev.outletId) }
            st.reason?.let { throw denied(it) }
            val s = with(tenancy) { readSettings(dev.outletId) }
            // one person per device at a time: signing in ends the previous person's session here
            update("UPDATE staff_sessions SET revoked = true WHERE device_id = ? AND NOT revoked", dev.id)
            update("INSERT INTO staff_sessions(token_hash, staff_id, device_id, outlet_id, idle_minutes) VALUES (?, ?, ?, ?, ?)",
                hash("staff:$token"), staffId, dev.id, dev.outletId, s.idleLockMinutes)
            val ctx = StaffCtx(dev, staffId, ok.name, ok.role, s.ownerOnlyVoid, ip)
            auditAs(ctx.actor, "LOGIN", dev.label)
            StaffLoginRes(token, StaffBrief(staffId.toString(), ok.name, ok.role.name), Perm.entries.filter { ctx.has(it) }.map { it.name }, s.idleLockMinutes)
        }
    }

    suspend fun logout(call: ApplicationCall) {
        val token = call.request.header(STAFF_HEADER) ?: call.request.cookieOr(STAFF_COOKIE, LEGACY_STAFF_COOKIE) ?: return
        db.tx(Scope.SYSTEM) { update("UPDATE staff_sessions SET revoked = true WHERE token_hash = ?", hash("staff:$token")) }
    }

    // ---------------------------------------------------------------- manager approvals (one action, two minutes, once)

    suspend fun approvers(c: StaffCtx, perm: Perm): List<StaffBrief> {
        val roles = Permissions.approverRoles(perm, c.ownerOnlyVoid).map { it.name }
        return db.tx(c.scope) {
            query("""SELECT id, name, role FROM staff WHERE business_id = ? AND active AND pin_hash <> ''
                     AND (all_outlets OR id IN (SELECT staff_id FROM staff_outlets WHERE outlet_id = ?)) ORDER BY name""", c.dev.businessId, c.dev.outletId) {
                StaffBrief(it.uuid("id").toString(), it.getString("name"), it.getString("role"))
            }.filter { it.role in roles }
        }
    }

    suspend fun approve(c: StaffCtx, r: ApproveReq): ApproveRes {
        val perm = runCatching { Perm.valueOf(r.perm) }.getOrNull() ?: throw bad("Unknown permission.")
        val approverId = runCatching { UUID.fromString(r.approverId) }.getOrNull() ?: throw notFound("Staff member not found.")
        val ok = when (val x = checkPin(c.dev, approverId, r.pin)) { is PinCheck.Ok -> x; else -> throw pinError(x) }
        if (ok.role !in Permissions.approverRoles(perm, c.ownerOnlyVoid)) throw denied("${ok.name} cannot approve this.")
        val token = Secrets.token()
        db.tx(c.scope) {
            update("INSERT INTO approvals(token_hash, outlet_id, perm, approver_id, requested_by, expires_at) VALUES (?, ?, ?, ?, ?, now() + interval '2 minutes')",
                hash("approval:$token"), c.dev.outletId, perm.name, approverId, c.staffId)
        }
        return ApproveRes(token, ok.name)
    }

    /**
     * Inside the business transaction: the acting staff member may do [perm] themselves, or [approval] is a valid unused
     * approval for it at this outlet (then it is used up). Returns the approver (null when the actor holds the permission).
     */
    fun Tx.authorize(c: StaffCtx, perm: Perm, approval: String?): Pair<UUID, String>? {
        if (c.has(perm)) return null
        val t = approval?.takeIf { it.length in 20..100 } ?: throw ApiError(HttpStatusCode.Forbidden, "APPROVAL_NEEDED", "Manager approval needed for: ${perm.label.en}", perm.name)
        // only for the person who asked for it (a manager's PIN given for one cashier's request cannot be used by another)
        return one("""UPDATE approvals a SET used_at = now() FROM staff s WHERE a.token_hash = ? AND a.outlet_id = ? AND a.perm = ? AND a.used_at IS NULL
                      AND a.expires_at > now() AND s.id = a.approver_id AND a.requested_by IS NOT DISTINCT FROM ?
                      RETURNING a.approver_id, s.name""", hash("approval:$t"), c.dev.outletId, perm.name, c.staffId) {
            it.uuid("approver_id")!! to it.getString("name")
        } ?: throw ApiError(HttpStatusCode.Forbidden, "APPROVAL_NEEDED", "The approval has expired or was already used. Ask again.", perm.name)
    }

    // ---------------------------------------------------------------- website: devices of an outlet

    suspend fun list(me: Me, outlet: UUID): List<DeviceRow> = db.tx(me.webScope) {
        with(tenancy) { requireOutlet(me, outlet) }
        query("""SELECT id, kind, label, name, platform, app_version, registered_at, last_seen, revoked_at IS NULL AS active, pending_offline, local_printers::text AS printers FROM devices
                 WHERE outlet_id = ? AND (revoked_at IS NULL OR revoked_at > now() - interval '30 days') ORDER BY revoked_at IS NOT NULL, kind, label""", outlet) {
            DeviceRow(it.uuid("id").toString(), it.getString("kind"), it.getString("label"), it.getString("name"), it.getString("platform"), it.getString("app_version"),
                it.getTimestamp("registered_at").time, it.millis("last_seen"), it.getBoolean("active"), it.getInt("pending_offline"),
                runCatching { json.decodeFromString<List<String>>(it.getString("printers")) }.getOrDefault(emptyList()))
        }
    }

    suspend fun revoke(me: Me, outlet: UUID, device: UUID, ip: String) {
        db.tx(me.webScope) {
            with(tenancy) { requireOutlet(me, outlet, "OWNER", "MANAGER") }
            if (update("UPDATE devices SET revoked_at = now() WHERE id = ? AND outlet_id = ? AND revoked_at IS NULL", device, outlet) == 0) throw notFound("Device not found.")
            update("UPDATE staff_sessions SET revoked = true WHERE device_id = ? AND NOT revoked", device)
            update("UPDATE outlets SET main_device = NULL WHERE id = ? AND main_device = ?", outlet, device)
            auditAs(Actor(accountId = me.id, outletId = outlet, deviceId = device, ip = ip), "DEVICE_REVOKE", "")
            with(LiveHub) { cutOffDevice(device) }
        }
        onRevoke(device)
    }

    suspend fun rename(me: Me, outlet: UUID, device: UUID, name: String, ip: String) = db.tx(me.webScope) {
        with(tenancy) { requireOutlet(me, outlet, "OWNER", "MANAGER") }
        val n = Validators.cleanName(name, 40)
        if (n.isEmpty()) throw bad("Enter a name.")
        if (update("UPDATE devices SET name = ? WHERE id = ? AND outlet_id = ?", n, device, outlet) == 0) throw notFound("Device not found.")
        auditAs(Actor(accountId = me.id, outletId = outlet, deviceId = device, ip = ip), "DEVICE_RENAME", n)
    }

    // ---------------------------------------------------------------- website: staff (PIN users)

    /** The outlets a manager limited to some outlets looks after; null when they (or the owner) cover the whole business. */
    private fun Tx.managedOutlets(me: Me, business: UUID, role: String): Set<UUID>? {
        if (role == "OWNER" || role == Roles.SUPPORT) return null
        val all = one("SELECT all_outlets FROM business_members WHERE business_id = ? AND account_id = ?", business, me.id) { it.getBoolean(1) } == true
        return if (all) null else query("SELECT outlet_id FROM outlet_members WHERE account_id = ? AND outlet_id IN (SELECT id FROM outlets WHERE business_id = ?)",
            me.id, business) { it.uuid("outlet_id")!! }.toSet()
    }

    suspend fun staffForWeb(me: Me, business: UUID): List<StaffDto> = db.tx(me.webScope) {
        val role = with(tenancy) { requireBusiness(me, business) }
        val mine = managedOutlets(me, business, role)
        query("""SELECT id, name, phone, role, active, all_outlets, pin_hash <> '' AS has_pin, locked_until > now() AS locked, account_id IS NOT NULL AS linked
                 FROM staff WHERE business_id = ? ORDER BY active DESC, CASE role WHEN 'OWNER' THEN 0 WHEN 'ADMIN' THEN 1 WHEN 'CASHIER' THEN 2 ELSE 3 END, name""", business) {
            listOf(it.uuid("id")!!, it.getString("name"), it.getString("phone"), it.getString("role"), it.getBoolean("active"), it.getBoolean("all_outlets"),
                it.getBoolean("has_pin"), it.getObject("locked") as Boolean? ?: false, it.getBoolean("linked"))
        }.map { r ->
            val outlets = if (r[5] as Boolean) emptyList() else query("SELECT outlet_id FROM staff_outlets WHERE staff_id = ?", r[0]) { it.uuid("outlet_id").toString() }
            StaffDto(r[0].toString(), r[1] as String, r[2] as String, r[3] as String, r[4] as Boolean, r[5] as Boolean, outlets, r[6] as Boolean, r[7] as Boolean, r[8] as Boolean)
        }.filter { st -> mine == null || st.allOutlets || st.outlets.any { UUID.fromString(it) in mine } }
    }

    suspend fun saveStaff(me: Me, business: UUID, r: StaffReq, ip: String): String {
        val role = runCatching { Role.valueOf(r.role) }.getOrNull() ?: throw bad("Choose a role.")
        val name = Validators.cleanName(r.name, 40)
        if (name.isEmpty()) throw bad("Enter a name.")
        if (r.phone.isNotBlank() && Phone.normalize(r.phone) == null) throw bad("Enter a valid 10-digit mobile number.")
        if (r.pin != null && !PinHasher.isValidPin(r.pin, pinLength(role)))
            throw bad("PIN must be ${pinLength(role)} digits and not easy to guess (no 1234 / 1111).")
        val outlets = r.outlets.map { runCatching { UUID.fromString(it) }.getOrNull() ?: throw bad("Unknown outlet.") }
        if (!r.allOutlets && outlets.isEmpty()) throw bad("Choose at least one outlet.")
        val hashed = r.pin?.let { PinHasher.hash(it) }
        // where the person works now, read past row-level security: a manager of some outlets cannot see the others' rows
        val current = r.id?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.let { sid ->
            db.tx(Scope.SYSTEM) {
                one("SELECT all_outlets FROM staff WHERE id = ? AND business_id = ?", sid, business) { it.getBoolean(1) }
                    ?.let { all -> all to query("SELECT outlet_id FROM staff_outlets WHERE staff_id = ?", sid) { it.uuid("outlet_id")!! }.toSet() }
            }
        }
        return db.tx(me.webScope) {
            val myRole = with(tenancy) { requireBusiness(me, business, "OWNER", "MANAGER") }
            // managers look after cashiers and waiters; owners and managers on devices are the owner's call
            if (myRole != "OWNER" && role != Role.CASHIER && role != Role.WAITER) throw denied("Only the owner can add or change owners and managers.")
            outlets.forEach { o -> if (one("SELECT 1 FROM outlets WHERE id = ? AND business_id = ?", o, business) { true } != true) throw bad("Unknown outlet.") }
            // a manager of some outlets looks after the staff of those outlets only
            val mine = managedOutlets(me, business, myRole)
            if (mine != null) {
                if (r.allOutlets || !mine.containsAll(outlets)) throw denied("You can give access only to your own outlets.")
                current?.let { (all, theirs) ->
                    if (all || !mine.containsAll(theirs)) throw denied("This person also works at outlets you do not manage. Ask the owner.")
                }
            }
            val id = if (r.id == null) {
                if (hashed == null) throw bad("Set a PIN.")
                if (one("SELECT 1 FROM staff WHERE business_id = ? AND lower(name) = lower(?) AND active", business, name) { true } == true) throw bad("Someone with this name already exists.")
                if (long("SELECT COUNT(*) FROM staff WHERE business_id = ? AND active", business) >= 500) throw bad("Too many staff. Remove people who have left.")
                one("""INSERT INTO staff(business_id, name, phone, role, pin_hash, pin_salt, all_outlets, active) VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
                    business, name, Phone.normalize(r.phone).orEmpty(), role.name, hashed.hashHex, hashed.saltHex, r.allOutlets, r.active) { it.uuid("id")!! }!!
            } else {
                val id = runCatching { UUID.fromString(r.id) }.getOrNull() ?: throw notFound("Staff member not found.")
                val old = one("SELECT role, account_id IS NOT NULL AS linked FROM staff WHERE id = ? AND business_id = ? FOR UPDATE", id, business) {
                    Role.valueOf(it.getString("role")) to it.getBoolean("linked") } ?: throw notFound("Staff member not found.")
                if (myRole != "OWNER" && old.first != Role.CASHIER && old.first != Role.WAITER) throw denied("Only the owner can change owners and managers.")
                if (old.second && (role != Role.OWNER || !r.active)) throw bad("The owner's own profile cannot be removed or given another role.")
                if (one("SELECT 1 FROM staff WHERE business_id = ? AND lower(name) = lower(?) AND active AND id <> ?", business, name, id) { true } == true) throw bad("Someone with this name already exists.")
                update("UPDATE staff SET name = ?, phone = ?, role = ?, all_outlets = ?, active = ?, updated_at = now() WHERE id = ?",
                    name, Phone.normalize(r.phone).orEmpty(), role.name, r.allOutlets, r.active, id)
                if (hashed != null) update("UPDATE staff SET pin_hash = ?, pin_salt = ?, pin_version = pin_version + 1, failed_attempts = 0, locked_until = NULL WHERE id = ?",
                    hashed.hashHex, hashed.saltHex, id)
                // a new PIN, a role change, or switching off ends their open sessions everywhere
                if (hashed != null || role != old.first || !r.active) update("UPDATE staff_sessions SET revoked = true WHERE staff_id = ? AND NOT revoked", id)
                id
            }
            update("DELETE FROM staff_outlets WHERE staff_id = ?", id)
            if (!r.allOutlets) outlets.forEach { update("INSERT INTO staff_outlets(staff_id, outlet_id) VALUES (?, ?)", id, it) }
            auditAs(Actor(accountId = me.id, businessId = business, ip = ip), if (r.id == null) "STAFF_CREATE" else "STAFF_UPDATE",
                "$name ${role.name} active=${r.active} pinChanged=${hashed != null}")
            id.toString()
        }
    }
}
