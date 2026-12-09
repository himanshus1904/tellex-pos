package com.tellex.cloud

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import com.tellex.pos.cloudproto.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.UUID

@Serializable class HasDeviceBody(val error: String, val code: String, val deviceName: String, val lastSeen: Long?)


data class DeviceCtx(val deviceId: UUID, val outletId: UUID, val epoch: Int, val current: Boolean) { val scope get() = Scope(outletId = outletId) }

class Outlets(private val db: Db, private val auth: Auth) {
    companion object {
        val ROLES = setOf("OWNER", "MANAGER", "ACCOUNTANT")
        private val TABLE = Regex("^[a-z][a-z0-9_]{0,39}$")
        const val MAX_ROWS = 500
        const val MAX_ROW_BYTES = 64 * 1024
    }

    suspend fun me(me: Me): MeRes = db.tx(me.scope) {
        val outlets = query("""SELECT o.id, o.name, m.role, d.name AS dname, d.last_seen, o.plan, o.plan_expires, o.addons FROM outlet_members m JOIN outlets o ON o.id = m.outlet_id
                               LEFT JOIN devices d ON d.id = o.main_device WHERE m.account_id = ? ORDER BY o.name""", me.id) {
            OutletDto(it.uuid("id").toString(), it.getString("name"), it.getString("role"), it.getString("dname"), it.getTimestamp("last_seen")?.time,
                it.getString("plan"), it.getDate("plan_expires")?.toString(), ai = com.tellex.cloud.ai.Ai.ADDON in it.getString("addons").split(',').map(String::trim))
        }
        MeRes(AccountDto(me.id.toString(), me.phone, me.name, me.admin), outlets)
    }

    /** The caller's role in [outlet], or a refusal. Admins act as owners. */
    fun Tx.role(me: Me, outlet: UUID): String =
        one("SELECT role FROM outlet_members WHERE outlet_id = ? AND account_id = ?", outlet, me.id) { it.getString(1) } ?: if (me.admin) "OWNER" else throw notFound("Outlet not found.")

    suspend fun create(me: Me, r: NewOutletReq, ip: String): OutletDto {
        val name = r.name.trim().replace(Regex("\\s+"), " ").take(80)
        if (name.length < 2) throw bad("Enter the outlet name.")
        return db.tx(me.scope) {
            if (long("SELECT COUNT(*) FROM outlet_members WHERE account_id = ? AND role = 'OWNER'", me.id) >= 50) throw bad("Too many outlets on one account. Contact your account manager.")
            // v3: every outlet belongs to a business; the old single-outlet flow makes one for it
            val b = one("INSERT INTO businesses(name, source, created_by) VALUES (?, 'LEGACY', ?) RETURNING id", name, me.id) { it.uuid("id")!! }!!
            update("INSERT INTO business_members(business_id, account_id, role, added_by) VALUES (?, ?, 'OWNER', ?)", b, me.id, me.id)
            val id = one("INSERT INTO outlets(name, created_by, business_id) VALUES (?, ?, ?) RETURNING id", name, me.id, b) { it.uuid("id")!! }!!
            update("INSERT INTO outlet_members(outlet_id, account_id, role, added_by) VALUES (?, ?, 'OWNER', ?)", id, me.id, me.id)
            update("INSERT INTO outlet_settings(outlet_id) VALUES (?)", id)
            audit(me.id, id, "OUTLET_CREATE", name, ip)
            OutletDto(id.toString(), name, "OWNER")
        }
    }

    suspend fun members(me: Me, outlet: UUID): List<MemberDto> = db.tx(me.scope) {
        role(me, outlet)
        query("SELECT a.phone, a.name, m.role FROM outlet_members m JOIN accounts a ON a.id = m.account_id WHERE m.outlet_id = ? ORDER BY m.role, a.name", outlet) {
            MemberDto(it.getString("phone"), it.getString("name"), it.getString("role"))
        }
    }

    suspend fun addMember(me: Me, outlet: UUID, r: MemberReq, ip: String) = db.tx(me.scope) {
        if (role(me, outlet) != "OWNER") throw denied("Only the owner can add people.")
        val phone = Phone.normalize(r.phone) ?: throw bad("Enter a valid 10-digit mobile number.")
        if (r.role !in ROLES - "OWNER") throw bad("Choose Manager or Accountant.")
        val acc = one("SELECT id FROM accounts WHERE phone = ?", phone) { it.uuid("id")!! } ?: one("INSERT INTO accounts(phone) VALUES (?) RETURNING id", phone) { it.uuid("id")!! }!!
        if (acc == me.id) throw bad("You are already the owner.")
        update("INSERT INTO outlet_members(outlet_id, account_id, role, added_by) VALUES (?, ?, ?, ?) ON CONFLICT (outlet_id, account_id) DO UPDATE SET role = EXCLUDED.role WHERE outlet_members.role <> 'OWNER'",
            outlet, acc, r.role, me.id)
        audit(me.id, outlet, "MEMBER_ADD", "${Phone.mask(phone)} ${r.role}", ip)
    }

    suspend fun removeMember(me: Me, outlet: UUID, phoneRaw: String, ip: String) = db.tx(me.scope) {
        if (role(me, outlet) != "OWNER") throw denied("Only the owner can remove people.")
        val phone = Phone.normalize(phoneRaw) ?: throw bad("Enter a valid 10-digit mobile number.")
        val n = update("DELETE FROM outlet_members m USING accounts a WHERE m.account_id = a.id AND a.phone = ? AND m.outlet_id = ? AND m.role <> 'OWNER'", phone, outlet)
        if (n == 0) throw notFound("Person not found.")
        audit(me.id, outlet, "MEMBER_REMOVE", Phone.mask(phone), ip)
    }

    /**
     * Makes the calling device the outlet's one main device. If another device is already active, [RegisterReq.takeover]
     * must be set: the old device is cut off and its later uploads are refused, so two devices can never both write.
     */
    suspend fun register(me: Me, outlet: UUID, r: RegisterReq, ip: String): RegisterRes {
        val token = Secrets.token()
        return db.tx(me.scope) {
            if (role(me, outlet) != "OWNER") throw denied("Only the owner can connect the main device.")
            val o = one("SELECT name, epoch, main_device FROM outlets WHERE id = ? FOR UPDATE", outlet) { Triple(it.getString(1), it.getInt(2), it.uuid("main_device")) } ?: throw notFound()
            val current = o.third?.let { d -> one("SELECT name, last_seen FROM devices WHERE id = ? AND revoked_at IS NULL", d) { it.getString(1) to it.getTimestamp(2)?.time } }
            if (current != null && !r.takeover)
                throw HasDevice(current.first, current.second)
            update("UPDATE devices SET revoked_at = now() WHERE outlet_id = ? AND revoked_at IS NULL", outlet)
            val epoch = o.second + 1
            val id = one("INSERT INTO devices(outlet_id, token_hash, name, device_code, app_version, epoch, registered_by, last_ip) VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
                outlet, auth.deviceTokenHash(token), r.name.take(60), r.deviceCode.take(20), r.appVersion.take(20), epoch, me.id, ip) { it.uuid("id")!! }!!
            update("UPDATE outlets SET epoch = ?, main_device = ? WHERE id = ?", epoch, id, outlet)
            update("INSERT INTO sync_cursors(outlet_id, device_id) VALUES (?, ?)", outlet, id)
            audit(me.id, outlet, if (current != null) "DEVICE_TAKEOVER" else "DEVICE_REGISTER", "${r.name.take(60)} epoch=$epoch", ip)
            RegisterRes(id.toString(), token, epoch, outlet.toString(), o.first)
        }
    }

    class HasDevice(val name: String, val lastSeen: Long?) : Exception()

    suspend fun devices(me: Me, outlet: UUID): List<DeviceInfoDto> = db.tx(me.scope) {
        role(me, outlet)
        query("SELECT id, name, app_version, registered_at, last_seen, revoked_at FROM devices WHERE outlet_id = ? ORDER BY registered_at DESC LIMIT 20", outlet) {
            DeviceInfoDto(it.uuid("id").toString(), it.getString("name"), it.getString("app_version"), it.getTimestamp("registered_at").time, it.getTimestamp("last_seen")?.time, it.getTimestamp("revoked_at") == null)
        }
    }

    suspend fun revokeDevice(me: Me, outlet: UUID, device: UUID, ip: String) = db.tx(me.scope) {
        if (role(me, outlet) != "OWNER") throw denied("Only the owner can disconnect a device.")
        if (update("UPDATE devices SET revoked_at = now() WHERE id = ? AND outlet_id = ? AND revoked_at IS NULL", device, outlet) == 0) throw notFound("Device not found.")
        update("UPDATE outlets SET main_device = NULL WHERE id = ? AND main_device = ?", outlet, device)
        audit(me.id, outlet, "DEVICE_REVOKE", device.toString(), ip)
    }

    // ---------------------------------------------------------------- device side

    /** Resolves "Authorization: Device <token>". A replaced device is still identified (current = false) so it can be told. */
    suspend fun device(call: ApplicationCall, ip: String): DeviceCtx {
        val token = call.request.header(HttpHeaders.Authorization)?.takeIf { it.startsWith("Device ") }?.removePrefix("Device ")?.trim() ?: throw unauth("Device not connected.")
        if (token.length !in 20..100) throw unauth("Device not connected.")
        val d = db.tx(Scope.SYSTEM) {
            one("SELECT d.id, d.outlet_id, d.epoch, d.revoked_at IS NULL AS active, o.main_device FROM devices d JOIN outlets o ON o.id = d.outlet_id WHERE d.token_hash = ?", auth.deviceTokenHash(token)) {
                DeviceCtx(it.uuid("id")!!, it.uuid("outlet_id")!!, it.getInt("epoch"), it.getBoolean("active") && it.uuid("main_device") == it.uuid("id"))
            }?.also { update("UPDATE devices SET last_seen = now(), last_ip = ? WHERE id = ?", ip, it.deviceId) }
        } ?: throw unauth("Device not connected.")
        return d
    }

    private fun requireCurrent(d: DeviceCtx, epoch: Int) {
        if (!d.current || epoch != d.epoch) throw ApiError(HttpStatusCode.Conflict, "DEVICE_REPLACED", "Another device is now the main device for this outlet.")
    }

    suspend fun hello(d: DeviceCtx): HelloRes = db.tx(d.scope) {
        one("SELECT name, plan, plan_expires, license_key, addons FROM outlets WHERE id = ?", d.outletId) {
            HelloRes(d.outletId.toString(), it.getString("name"), d.epoch, d.current, it.getString("plan"), it.getDate("plan_expires")?.toString(),
                if (d.current) it.getString("license_key") else "", it.getString("addons").split(',').map(String::trim).filter(String::isNotEmpty), System.currentTimeMillis())
        } ?: throw notFound()
    }

    suspend fun snapshotStart(d: DeviceCtx, r: SnapshotStartReq): SnapshotRes {
        requireCurrent(d, r.epoch)
        val id = Secrets.token(12)
        db.tx(d.scope) { update("UPDATE sync_cursors SET snapshot = ?, snapshot_seq = ? WHERE outlet_id = ? AND device_id = ?", id, r.seq, d.outletId, d.deviceId) }
        return SnapshotRes(id)
    }

    /** Rows the device did not send in its snapshot and that were not written since it began are gone on the device: mark them deleted. */
    suspend fun snapshotFinish(d: DeviceCtx, r: SnapshotFinishReq): SnapshotFinishRes {
        requireCurrent(d, r.epoch)
        return db.tx(d.scope) {
            val seq = one("SELECT snapshot_seq FROM sync_cursors WHERE outlet_id = ? AND device_id = ? AND snapshot = ?", d.outletId, d.deviceId, r.snapshot) { it.getLong(1) }
                ?: throw bad("Unknown snapshot.", "BAD_SNAPSHOT")
            val n = update("UPDATE sync_rows SET deleted = true, data = NULL, updated_at = now() WHERE outlet_id = ? AND NOT deleted AND snapshot <> ? AND (epoch, seq) < (?, ?)",
                d.outletId, r.snapshot, d.epoch, seq)
            update("UPDATE sync_cursors SET snapshot = '' WHERE outlet_id = ? AND device_id = ?", d.outletId, d.deviceId)
            audit(null, d.outletId, "SNAPSHOT_DONE", "removed=$n", "")
            SnapshotFinishRes(n)
        }
    }

    /** Stores a batch. Each row wins only if it is at least as new as what is stored: (epoch, seq) never goes back. */
    suspend fun push(d: DeviceCtx, r: PushReq): PushRes {
        requireCurrent(d, r.epoch)
        if (r.rows.size > MAX_ROWS) throw bad("Too many rows in one batch.")
        val batch = r.rows.map { row ->
            if (!TABLE.matches(row.t) || row.k.isEmpty() || row.k.length > 120 || row.op !in setOf("I", "U", "D") || row.s < 0 || row.s > r.toSeq) throw bad("Bad row ${row.t}/${row.k.take(20)}.")
            val data = if (row.op == "D") null else (row.d ?: throw bad("Row ${row.t}/${row.k.take(20)} has no data.")).toString()
            if (data != null && data.length > MAX_ROW_BYTES) throw bad("Row ${row.t}/${row.k.take(20)} is too large.")
            arrayOf<Any?>(d.outletId, row.t, row.k, data?.let { Tx.Json(it) }, row.op == "D", d.epoch, row.s, r.snapshot.take(40))
        }
        return db.tx(d.scope) {
            val stored = batch(
                """INSERT INTO sync_rows(outlet_id, tbl, row_key, data, deleted, epoch, seq, snapshot) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                   ON CONFLICT (outlet_id, tbl, row_key) DO UPDATE SET data = EXCLUDED.data, deleted = EXCLUDED.deleted, epoch = EXCLUDED.epoch, seq = EXCLUDED.seq,
                     snapshot = CASE WHEN EXCLUDED.snapshot <> '' THEN EXCLUDED.snapshot ELSE sync_rows.snapshot END, updated_at = now()
                   WHERE (sync_rows.epoch, sync_rows.seq) <= (EXCLUDED.epoch, EXCLUDED.seq)""", batch,
            ).count { it != 0 }
            val confirmed = one("""UPDATE sync_cursors SET confirmed_seq = GREATEST(confirmed_seq, ?), last_push_at = now(), rows_total = rows_total + ?, last_error = ''
                                   WHERE outlet_id = ? AND device_id = ? RETURNING confirmed_seq""", r.toSeq, r.rows.size, d.outletId, d.deviceId) { it.getLong(1) } ?: r.toSeq
            PushRes(confirmed, stored)
        }
    }

    suspend fun rows(d: DeviceCtx, after: String?, limit: Int): RowsPage = db.tx(d.scope) {
        val (t, k) = after?.split('|', limit = 2)?.takeIf { it.size == 2 }?.let { it[0] to it[1] } ?: ("" to "")
        val n = limit.coerceIn(1, 1000)
        val rows = query("""SELECT tbl, row_key, data, epoch, seq FROM sync_rows WHERE outlet_id = ? AND NOT deleted AND (tbl, row_key) > (?, ?)
                            ORDER BY tbl, row_key LIMIT ?""", d.outletId, t, k, n) {
            RowDto(it.getString("tbl"), it.getString("row_key"), "U", it.getLong("seq"), json.parseToJsonElement(it.getString("data")) as JsonObject)
        }
        RowsPage(rows, rows.takeIf { it.size == n }?.last()?.let { "${it.t}|${it.k}" })
    }

    suspend fun changes(d: DeviceCtx, after: Long): List<ChangeDto> = db.tx(d.scope) {
        if (!d.current) return@tx emptyList()
        query("SELECT id, kind, payload, created_at FROM config_changes WHERE outlet_id = ? AND id > ? AND applied_at IS NULL ORDER BY id LIMIT 100", d.outletId, after) {
            ChangeDto(it.getLong("id"), it.getString("kind"), json.parseToJsonElement(it.getString("payload")) as JsonObject, it.getTimestamp("created_at").time)
        }
    }

    suspend fun ack(d: DeviceCtx, r: AckReq) = db.tx(d.scope) {
        update("UPDATE config_changes SET applied_at = now(), result = ? WHERE id = ? AND outlet_id = ?", r.result.take(300), r.id, d.outletId)
    }
}
