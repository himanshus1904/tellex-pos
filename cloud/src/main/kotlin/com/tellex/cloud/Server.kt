package com.tellex.cloud

import com.tellex.pos.cloudproto.*

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.time.LocalDate
import java.util.UUID

@Serializable class AdminOutlet(val id: String, val name: String, val ownerPhone: String, val createdAt: Long, val device: String?, val deviceCode: String?,
    val lastSeen: Long?, val lastPush: Long?, val rows: Long, val plan: String, val planExpires: String?, val hasKey: Boolean, val addons: String, val note: String,
    val aiCap: Int = 0, val aiUsed: Int = 0)
/** [licenseKey] null or blank keeps the current key. */
@Serializable class LicenseReq(val plan: String = "", val planExpires: String? = null, val licenseKey: String? = null, val addons: String = "", val note: String = "",
    /** AI Assistant questions per month for this outlet; null keeps the current allowance. */
    val aiMonthlyCap: Int? = null)

@Serializable class RenameReq(val name: String)

class Admin(private val db: Db) {
    suspend fun outlets(me: Me): List<AdminOutlet> {
        if (!me.admin) throw denied()
        return db.tx(Scope.SYSTEM) {
            query("""SELECT o.id, o.name, o.created_at, a.phone, d.name AS dname, d.device_code, d.last_seen, c.last_push_at, COALESCE(c.rows_total, 0) AS rows,
                            o.plan, o.plan_expires, o.license_key <> '' AS has_key, o.addons, o.note, o.ai_monthly_cap,
                            COALESCE((SELECT u.messages FROM ai_usage u WHERE u.outlet_id = o.id AND u.month = date_trunc('month', now() AT TIME ZONE 'Asia/Kolkata')::date), 0) AS ai_used
                     FROM outlets o JOIN accounts a ON a.id = o.created_by LEFT JOIN devices d ON d.id = o.main_device LEFT JOIN sync_cursors c ON c.device_id = o.main_device
                     ORDER BY o.created_at DESC LIMIT 2000""") {
                AdminOutlet(it.uuid("id").toString(), it.getString("name"), it.getString("phone"), it.getTimestamp("created_at").time, it.getString("dname"), it.getString("device_code"),
                    it.getTimestamp("last_seen")?.time, it.getTimestamp("last_push_at")?.time, it.getLong("rows"), it.getString("plan"), it.getDate("plan_expires")?.toString(),
                    it.getBoolean("has_key"), it.getString("addons"), it.getString("note"), it.getInt("ai_monthly_cap"), it.getInt("ai_used"))
            }
        }
    }

    /** Tellex sets an outlet's plan and pastes the activation key made for its device; the device picks the key up by itself. */
    suspend fun setLicense(me: Me, outlet: UUID, r: LicenseReq, ip: String) {
        if (!me.admin) throw denied()
        val expires = r.planExpires?.takeIf { it.isNotBlank() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() ?: throw bad("Date must be YYYY-MM-DD.") }
        val key = r.licenseKey?.trim().orEmpty()
        if (key.isNotEmpty() && !key.startsWith("TLX1-")) throw bad("That is not a Tellex activation key.")
        val addons = r.addons.split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }
        if (addons.any { !Regex("^[A-Z_]{2,20}$").matches(it) }) throw bad("Add-ons are words like RECON, separated by commas.")
        if (r.aiMonthlyCap != null && r.aiMonthlyCap !in 0..100_000) throw bad("AI questions per month must be 0 to 1,00,000.")
        db.tx(Scope.SYSTEM) {
            r.aiMonthlyCap?.let { update("UPDATE outlets SET ai_monthly_cap = ? WHERE id = ?", it, outlet) }
            if (update("UPDATE outlets SET plan = ?, plan_expires = ?, license_key = CASE WHEN ? = '' THEN license_key ELSE ? END, addons = ?, note = ? WHERE id = ?", r.plan.take(30), expires, key.take(400), key.take(400), addons.joinToString(","), r.note.take(500), outlet) == 0) throw notFound()
            audit(me.id, outlet, "LICENSE_SET", "plan=${r.plan.take(30)} expires=$expires key=${key.isNotEmpty()} addons=${addons.joinToString(",")}" + (r.aiMonthlyCap?.let { " aiCap=$it" } ?: ""), ip)
        }
    }
}

/** [aiProvider] replaces the configured model (tests use a scripted one). */
class CloudApp(val cfg: CloudConfig, aiProvider: com.tellex.cloud.ai.LlmProvider? = null, aiConfig: com.tellex.cloud.ai.AiConfig? = null) {
    val db = Db(cfg)
    val auth = Auth(db, cfg)
    val outlets = Outlets(db, auth)
    val reports = Reports(db, outlets)
    val admin = Admin(db)
    val billPage = BillPage(db)
    val jobs = Jobs(db, cfg)
    val online = Online(db, cfg, outlets) { outlet, kind -> jobs.alert(outlet, kind) }
    val recon = Recon(db, outlets)
    val tenancy = Tenancy(db, cfg)
    val devices = Devices(db, cfg, tenancy)
    val live = LiveHub().also { hub -> devices.onRevoke = { hub.closeDevice(it) } }
    val pos = PosServices(db, devices)
    val ai: com.tellex.cloud.ai.Ai = if (aiProvider != null)
        com.tellex.cloud.ai.Ai(db, aiConfig ?: com.tellex.cloud.ai.AiConfig(enabled = true, provider = aiProvider.name), aiProvider,
            com.tellex.cloud.ai.AiTools(db, reports, com.tellex.cloud.ai.HelpIndex.load()))
    else com.tellex.cloud.ai.Ai.build(db, aiConfig ?: com.tellex.cloud.ai.AiConfig.fromEnv(dev = cfg.dev), reports)
    val trustProxy = System.getenv("TELLEX_TRUST_PROXY") == "1"
    val otpLimiter = RateLimiter(20, 60_000)
    val apiLimiter = RateLimiter(600, 60_000)
}

internal fun ApplicationCall.uuidParam(name: String): UUID = runCatching { UUID.fromString(parameters[name]) }.getOrNull() ?: throw notFound()
private fun ApplicationCall.longParam(name: String, def: Long): Long = request.queryParameters[name]?.toLongOrNull() ?: def

/** Session cookie for the browser POS (API and website are on the same site, so SameSite=Strict still works). */
private fun ApplicationCall.setCookie(name: String, value: String, maxAgeSeconds: Long?) {
    val secure = request.local.scheme == "https" || request.header("X-Forwarded-Proto") == "https"
    response.header("Set-Cookie", "$name=$value; Path=/" + (maxAgeSeconds?.let { "; Max-Age=$it" } ?: "") + "; HttpOnly; SameSite=Strict" + if (secure) "; Secure" else "")
}

fun Application.tellex(app: CloudApp) {
    install(WebSockets) {
        pingPeriodMillis = 25_000
        timeoutMillis = 60_000
        maxFrameSize = 64 * 1024
    }
    val log = LoggerFactory.getLogger("server")
    // The website runs on its own address (Vercel); only the configured origins may call with cookies.
    intercept(io.ktor.server.application.ApplicationCallPipeline.Plugins) {
        val origin = call.request.header("Origin")?.trimEnd('/')
        if (origin != null && origin.lowercase() in app.cfg.allowedOrigins) {
            call.response.header("Access-Control-Allow-Origin", origin)
            call.response.header("Access-Control-Allow-Credentials", "true")
            call.response.header("Vary", "Origin")
            if (call.request.local.method == io.ktor.http.HttpMethod.Options) {
                call.response.header("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE")
                call.response.header("Access-Control-Allow-Headers", "Content-Type, Authorization, X-Tellex, X-Tellex-Portal, X-Tellex-Web, X-Staff-Session")
                call.response.header("Access-Control-Max-Age", "600")
                call.respond(HttpStatusCode.NoContent)
                finish()
            }
        }
    }
    routing {
        suspend fun ApplicationCall.limited(block: suspend () -> Any) = handle {
            if (!app.apiLimiter.allow(ip(app.trustProxy))) throw ApiError(HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many requests. Please slow down.")
            block()
        }

        get("/healthz") { call.respondText("ok") }

        // ---- sign-in
        post("/v1/auth/otp") {
            call.limited {
                val ip = call.ip(app.trustProxy)
                if (!app.otpLimiter.allow(ip)) throw ApiError(HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many requests. Please wait a minute.")
                app.auth.requestOtp(call.receiveJson<OtpReq>(4096).phone, ip).toJson()
            }
        }
        post("/v1/auth/verify") {
            call.limited {
                val r = app.auth.verify(call.receiveJson(4096), call.ip(app.trustProxy), call.request.header("User-Agent").orEmpty())
                // the portal uses an HttpOnly cookie; the app keeps the token itself
                if (call.request.header("X-Tellex-Portal") == "1") {
                    val secure = call.request.local.scheme == "https" || call.request.header("X-Forwarded-Proto") == "https"
                    call.response.header("Set-Cookie", "${Auth.COOKIE}=${r.token}; Path=/; Max-Age=${Auth.SESSION_DAYS * 86_400}; HttpOnly; SameSite=Strict" + if (secure) "; Secure" else "")
                    SessionRes("", r.account).toJson()
                } else r.toJson()
            }
        }
        post("/v1/auth/logout") {
            call.limited { app.auth.logout(call); call.response.header("Set-Cookie", "${Auth.COOKIE}=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict"); Unit }
        }

        // ---- account
        get("/v1/me") { call.limited { app.outlets.me(app.auth.me(call)).toJson() } }
        post("/v1/outlets") { call.limited { app.outlets.create(app.auth.me(call), call.receiveJson(4096), call.ip(app.trustProxy)).toJson() } }
        get("/v1/outlets/{id}/members") { call.limited { app.outlets.members(app.auth.me(call), call.uuidParam("id")).toJson() } }
        post("/v1/outlets/{id}/members") { call.limited { app.outlets.addMember(app.auth.me(call), call.uuidParam("id"), call.receiveJson(4096), call.ip(app.trustProxy)) } }
        delete("/v1/outlets/{id}/members/{phone}") { call.limited { app.outlets.removeMember(app.auth.me(call), call.uuidParam("id"), call.parameters["phone"].orEmpty(), call.ip(app.trustProxy)) } }
        get("/v1/outlets/{id}/devices") { call.limited { app.outlets.devices(app.auth.me(call), call.uuidParam("id")).toJson() } }
        delete("/v1/outlets/{id}/devices/{device}") { call.limited { app.outlets.revokeDevice(app.auth.me(call), call.uuidParam("id"), call.uuidParam("device"), call.ip(app.trustProxy)) } }
        post("/v1/outlets/{id}/devices") {
            call.limited {
                try { app.outlets.register(app.auth.me(call), call.uuidParam("id"), call.receiveJson(4096), call.ip(app.trustProxy)).toJson() }
                catch (e: Outlets.HasDevice) {
                    throw ApiError(HttpStatusCode.Conflict, "HAS_DEVICE", "${e.name.ifBlank { "Another device" }} is already the main device for this outlet.")
                }
            }
        }

        // ---- main device
        get("/v1/device/hello") { call.limited { app.outlets.hello(app.outlets.device(call, call.ip(app.trustProxy))).toJson() } }
        post("/v1/sync/push") { call.limited { app.outlets.push(app.outlets.device(call, call.ip(app.trustProxy)), call.receiveJson(16L * 1024 * 1024)).toJson() } }
        post("/v1/sync/snapshot/start") { call.limited { app.outlets.snapshotStart(app.outlets.device(call, call.ip(app.trustProxy)), call.receiveJson(4096)).toJson() } }
        post("/v1/sync/snapshot/finish") { call.limited { app.outlets.snapshotFinish(app.outlets.device(call, call.ip(app.trustProxy)), call.receiveJson(4096)).toJson() } }
        get("/v1/sync/rows") { call.limited { app.outlets.rows(app.outlets.device(call, call.ip(app.trustProxy)), call.request.queryParameters["after"], call.longParam("limit", 500).toInt()).toJson() } }
        get("/v1/sync/changes") { call.limited { app.outlets.changes(app.outlets.device(call, call.ip(app.trustProxy)), call.longParam("after", 0)).toJson() } }
        post("/v1/sync/changes/ack") { call.limited { app.outlets.ack(app.outlets.device(call, call.ip(app.trustProxy)), call.receiveJson(4096)) } }

        // ---- Zomato / Swiggy: integrator webhook (token in X-Tellex-Token header or ?token=)
        post("/v1/hooks/{provider}/{outlet}") {
            call.handle {
                val token = call.request.header("X-Tellex-Token") ?: call.request.queryParameters["token"].orEmpty()
                app.online.webhook(call.parameters["provider"].orEmpty(), call.uuidParam("outlet"), token, call.body(1024 * 1024))
                Unit
            }
        }
        get("/v1/device/orders") {
            call.limited {
                app.online.longPoll(app.outlets.device(call, call.ip(app.trustProxy)), call.request.queryParameters["cursor"].orEmpty(),
                    call.request.queryParameters["wait"]?.toIntOrNull() ?: 0).toJson()
            }
        }
        post("/v1/device/orders/ack") { call.limited { app.online.ack(app.outlets.device(call, call.ip(app.trustProxy)), call.receiveJson<com.tellex.pos.cloudproto.AggAckReq>(16_384).ids) } }
        post("/v1/device/orders/{id}/action") {
            call.limited {
                val d = app.outlets.device(call, call.ip(app.trustProxy))
                if (!d.current) throw ApiError(HttpStatusCode.Conflict, "DEVICE_REPLACED", "Another device is now the main device for this outlet.")
                val r = call.receiveJson<com.tellex.pos.cloudproto.AggActionReq>(8192)
                app.online.act(d.scope, d.outletId, call.parameters["id"]?.toLongOrNull() ?: throw notFound(), r, r.actor.ifBlank { "Restaurant" }).toJson()
            }
        }
        post("/v1/device/store") { call.limited { val d = app.outlets.device(call, call.ip(app.trustProxy)); val r = call.receiveJson<com.tellex.pos.cloudproto.StoreToggleReq>(4096); app.online.toggleStore(d.scope, d.outletId, r, r.actor) } }
        post("/v1/device/items") { call.limited { val d = app.outlets.device(call, call.ip(app.trustProxy)); val r = call.receiveJson<com.tellex.pos.cloudproto.ItemToggleReq>(65_536); app.online.toggleItems(d.scope, d.outletId, r, r.actor) } }
        post("/v1/device/menu") { call.limited { val d = app.outlets.device(call, call.ip(app.trustProxy)); "{\"items\":${app.online.pushMenu(d.scope, d.outletId, call.receiveJson<com.tellex.pos.cloudproto.StoreToggleReq>(4096).actor)}}" } }
        post("/v1/outlets/{id}/menu-push") {
            call.limited {
                val me = app.auth.me(call); val outlet = call.uuidParam("id")
                if (app.db.tx(me.scope) { with(app.outlets) { role(me, outlet) } } != "OWNER") throw denied("Only the owner can send the menu.")
                "{\"items\":${app.online.pushMenu(me.scope, outlet, me.name.ifBlank { "owner" } + " (owner app)")}}"
            }
        }
        get("/v1/outlets/{id}/channel") { call.limited { app.online.channel(app.auth.me(call), call.uuidParam("id"))?.toJson() ?: "null" } }
        post("/v1/outlets/{id}/channel") { call.limited { app.online.saveChannel(app.auth.me(call), call.uuidParam("id"), call.receiveJson(8192), call.ip(app.trustProxy)).toJson() } }
        get("/v1/outlets/{id}/online-orders") { call.limited { app.online.portalOrders(app.auth.me(call), call.uuidParam("id")).toJson() } }
        post("/v1/outlets/{id}/online-orders/{oid}/action") {
            call.limited {
                val me = app.auth.me(call); val outlet = call.uuidParam("id")
                val role = app.db.tx(me.scope) { with(app.outlets) { role(me, outlet) } }
                if (role == "ACCOUNTANT") throw denied("Accountants cannot accept or reject orders.")
                app.online.act(me.scope, outlet, call.parameters["oid"]?.toLongOrNull() ?: throw notFound(), call.receiveJson(8192), "${me.name.ifBlank { Phone.mask(me.phone) }} (owner app)").toJson()
            }
        }

        // ---- payout reconciliation (add-on). The file is the raw request body.
        post("/v1/outlets/{id}/payout-files") {
            call.limited {
                val me = app.auth.me(call)
                app.recon.upload(me, call.uuidParam("id"), call.request.queryParameters["platform"].orEmpty(), call.request.queryParameters["name"].orEmpty(),
                    call.bodyBytes(Recon.MAX_BYTES), call.ip(app.trustProxy)).toJson()
            }
        }
        get("/v1/outlets/{id}/payout-files") { call.limited { app.recon.files(app.auth.me(call), call.uuidParam("id")).toJson() } }
        get("/v1/outlets/{id}/payout-files/{fid}") { call.limited { app.recon.detail(app.auth.me(call), call.uuidParam("id"), call.parameters["fid"]?.toLongOrNull() ?: throw notFound()).toJson() } }
        get("/v1/outlets/{id}/payout-files/{fid}/export") { call.limited { app.recon.export(app.auth.me(call), call.uuidParam("id"), call.parameters["fid"]?.toLongOrNull() ?: throw notFound()) } }
        post("/v1/outlets/{id}/payout-files/{fid}/rerun") {
            call.limited { app.recon.rerun(app.auth.me(call), call.uuidParam("id"), call.parameters["fid"]?.toLongOrNull() ?: throw notFound(), call.ip(app.trustProxy)).toJson() }
        }
        delete("/v1/outlets/{id}/payout-files/{fid}") {
            call.limited { app.recon.delete(app.auth.me(call), call.uuidParam("id"), call.parameters["fid"]?.toLongOrNull() ?: throw notFound(), call.ip(app.trustProxy)) }
        }
        post("/v1/outlets/{id}/recon-issues/{iid}") {
            call.limited { app.recon.updateIssue(app.auth.me(call), call.uuidParam("id"), call.parameters["iid"]?.toLongOrNull() ?: throw notFound(), call.receiveJson(4096), call.ip(app.trustProxy)) }
        }

        // ---- AI Assistant (add-on). Answers stream as text/event-stream; refusals are normal JSON errors.
        post("/v1/ai/chat") { call.limited { val p = app.ai.preparePortal(app.auth.me(call), call.receiveJson(16_384)); app.ai.stream(call, p); Streamed } }
        post("/v1/ai/feedback") { call.limited { val me = app.auth.me(call); app.ai.feedback(me.scope, "acct:${me.id}", call.receiveJson(4096)) } }
        post("/v1/device/ai/chat") {
            call.limited { val d = app.outlets.device(call, call.ip(app.trustProxy)); val p = app.ai.prepareDevice(d, call.receiveJson(16_384)); app.ai.stream(call, p); Streamed }
        }
        post("/v1/device/ai/feedback") {
            call.limited { val d = app.outlets.device(call, call.ip(app.trustProxy)); app.ai.feedback(d.scope, "dev:${d.deviceId}", call.receiveJson(4096)) }
        }

        // ---- owner portal data
        get("/v1/reports/dashboard") {
            call.limited {
                val now = System.currentTimeMillis()
                app.reports.dashboard(app.auth.me(call), call.request.queryParameters["outlet"] ?: "all", call.longParam("from", now - 86_400_000), call.longParam("to", now)).toJson()
            }
        }
        get("/v1/reports/bills") {
            call.limited {
                val now = System.currentTimeMillis()
                app.reports.bills(app.auth.me(call), call.request.queryParameters["outlet"] ?: "all", call.longParam("from", now - 86_400_000), call.longParam("to", now),
                    call.request.queryParameters["q"].orEmpty(), call.request.queryParameters["status"]?.takeIf { it.isNotBlank() }).toJson()
            }
        }

        // ---- v3 businesses, onboarding, outlet profile and settings (website)
        get("/v1/businesses") { call.limited { app.tenancy.mine(app.auth.me(call)).toJson() } }
        post("/v1/signup") { call.limited { app.tenancy.signup(app.auth.me(call), call.receiveJson(4096), call.ip(app.trustProxy)).toJson() } }
        post("/v1/businesses/{id}/outlets") { call.limited { "{\"id\":\"${app.tenancy.addOutlet(app.auth.me(call), call.uuidParam("id"), call.receiveJson(4096), call.ip(app.trustProxy))}\"}" } }
        get("/v1/businesses/{id}/members") { call.limited { app.tenancy.members(app.auth.me(call), call.uuidParam("id")).toJson() } }
        post("/v1/businesses/{id}/members") { call.limited { app.tenancy.saveMember(app.auth.me(call), call.uuidParam("id"), call.receiveJson(4096), call.ip(app.trustProxy)) } }
        delete("/v1/businesses/{id}/members/{phone}") { call.limited { app.tenancy.removeMember(app.auth.me(call), call.uuidParam("id"), call.parameters["phone"].orEmpty(), call.ip(app.trustProxy)) } }
        get("/v1/businesses/{id}/staff") { call.limited { app.devices.staffForWeb(app.auth.me(call), call.uuidParam("id")).toJson() } }
        post("/v1/businesses/{id}/staff") { call.limited { "{\"id\":\"${app.devices.saveStaff(app.auth.me(call), call.uuidParam("id"), call.receiveJson(4096), call.ip(app.trustProxy))}\"}" } }
        get("/v1/outlets/{id}/profile") { call.limited { app.tenancy.profile(app.auth.me(call), call.uuidParam("id")).toJson() } }
        put("/v1/outlets/{id}/profile") { call.limited { app.tenancy.saveProfile(app.auth.me(call), call.uuidParam("id"), call.receiveJson(8192), call.ip(app.trustProxy)) } }
        get("/v1/outlets/{id}/settings") { call.limited { app.tenancy.settings(app.auth.me(call), call.uuidParam("id")).toJson() } }
        put("/v1/outlets/{id}/settings") { call.limited { app.tenancy.saveSettings(app.auth.me(call), call.uuidParam("id"), call.receiveJson(8192), call.ip(app.trustProxy)) } }
        post("/v1/outlets/{id}/device-codes") { call.limited { app.devices.createCode(app.auth.me(call), call.uuidParam("id"), call.receiveJson(4096), call.ip(app.trustProxy)).toJson() } }
        get("/v1/outlets/{id}/registered-devices") { call.limited { app.devices.list(app.auth.me(call), call.uuidParam("id")).toJson() } }
        delete("/v1/outlets/{id}/registered-devices/{device}") { call.limited { app.devices.revoke(app.auth.me(call), call.uuidParam("id"), call.uuidParam("device"), call.ip(app.trustProxy)) } }
        post("/v1/outlets/{id}/registered-devices/{device}/name") {
            call.limited { app.devices.rename(app.auth.me(call), call.uuidParam("id"), call.uuidParam("device"), call.receiveJson<RenameReq>(1024).name, call.ip(app.trustProxy)) }
        }

        // ---- v3 registered devices: registration, hello, staff PIN sign-in, approvals
        post("/v1/devices/register") {
            call.limited {
                val ip = call.ip(app.trustProxy)
                if (!app.otpLimiter.allow("reg:$ip")) throw ApiError(HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many tries. Please wait a minute.")
                val r = app.devices.register(call.receiveJson(4096), ip)
                // the browser POS keeps its device token in an HttpOnly cookie instead of handing it to page scripts
                if (call.request.header("X-Tellex-Web") == "1") { call.setCookie(Devices.DEVICE_COOKIE, r.token, 400L * 86_400); DeviceRegisterRes(r.deviceId, "", r.kind, r.label, r.outletId, r.outletName, r.businessId, r.businessName, r.server).toJson() }
                else r.toJson()
            }
        }
        get("/v1/device/hello2") {
            call.limited {
                val ip = call.ip(app.trustProxy)
                val dev = app.devices.device(call, ip)
                val staff = if (call.request.header(Devices.STAFF_HEADER) != null || call.request.cookies[Devices.STAFF_COOKIE] != null) runCatching { app.devices.staff(call, ip) }.getOrNull() else null
                call.request.queryParameters["pending"]?.toIntOrNull()?.let { app.devices.setPending(dev, it) }
                app.devices.hello(dev, staff).toJson()
            }
        }
        get("/v1/device/staff") { call.limited { app.devices.staffList(app.devices.device(call, call.ip(app.trustProxy))).toJson() } }
        post("/v1/device/login") {
            call.limited {
                val ip = call.ip(app.trustProxy)
                val r = app.devices.login(app.devices.device(call, ip), call.receiveJson(1024), ip)
                if (call.request.header("X-Tellex-Web") == "1") { call.setCookie(Devices.STAFF_COOKIE, r.token, null); StaffLoginRes("", r.staff, r.perms, r.idleMinutes).toJson() }
                else r.toJson()
            }
        }
        post("/v1/device/logout") { call.limited { app.devices.logout(call); if (call.request.cookies[Devices.STAFF_COOKIE] != null) call.setCookie(Devices.STAFF_COOKIE, "", 0); Unit } }
        get("/v1/device/approvers") {
            call.limited {
                val c = app.devices.staff(call, call.ip(app.trustProxy))
                val perm = runCatching { com.tellex.pos.core.Perm.valueOf(call.request.queryParameters["perm"].orEmpty()) }.getOrNull() ?: throw bad("Unknown permission.")
                app.devices.approvers(c, perm).toJson()
            }
        }
        post("/v1/device/approve") {
            call.limited {
                val ip = call.ip(app.trustProxy)
                if (!app.otpLimiter.allow("approve:$ip")) throw ApiError(HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many tries. Please wait a minute.")
                app.devices.approve(app.devices.staff(call, ip), call.receiveJson(1024)).toJson()
            }
        }

        // ---- v3 POS: counter, waiter, kitchen, print stations, live pings, website setup and money
        posApi(app) { block -> limited(block) }

        // ---- v3 Tellex super admin
        get("/v1/admin/businesses") { call.limited { app.tenancy.adminList(app.auth.me(call), call.request.queryParameters["status"]).toJson() } }
        post("/v1/admin/businesses") { call.limited { "{\"id\":\"${app.tenancy.adminCreate(app.auth.me(call), call.receiveJson(4096), call.ip(app.trustProxy))}\"}" } }
        post("/v1/admin/businesses/{id}/status") { call.limited { app.tenancy.adminSetStatus(app.auth.me(call), call.uuidParam("id"), call.receiveJson(4096), call.ip(app.trustProxy)) } }
        post("/v1/admin/outlets/{id}/plan") { call.limited { app.tenancy.adminSetOutlet(app.auth.me(call), call.uuidParam("id"), call.receiveJson(4096), call.ip(app.trustProxy)) } }
        get("/v1/admin/admins") { call.limited { app.tenancy.admins(app.auth.me(call)).toJson() } }
        post("/v1/admin/admins") { call.limited { app.tenancy.addAdmin(app.auth.me(call), call.receiveJson(1024), call.ip(app.trustProxy)) } }
        delete("/v1/admin/admins/{phone}") { call.limited { app.tenancy.removeAdmin(app.auth.me(call), call.parameters["phone"].orEmpty(), call.ip(app.trustProxy)) } }
        get("/v1/admin/settings") { call.limited { app.tenancy.platformSettings(app.auth.me(call)).toJson() } }
        post("/v1/admin/settings") { call.limited { app.tenancy.savePlatformSettings(app.auth.me(call), call.receiveJson(1024), call.ip(app.trustProxy)) } }

        // ---- Tellex admin
        get("/v1/admin/outlets") { call.limited { app.admin.outlets(app.auth.me(call)).toJson() } }
        post("/v1/admin/outlets/{id}/license") { call.limited { app.admin.setLicense(app.auth.me(call), call.uuidParam("id"), call.receiveJson(8192), call.ip(app.trustProxy)) } }

        // ---- public bill copy (link in the customer's bill message)
        get("/b/{uuid}") {
            call.securityHeaders()
            call.response.header("X-Robots-Tag", "noindex")
            call.response.header("Content-Security-Policy", "default-src 'none'; style-src 'self'; frame-ancestors 'none'; base-uri 'none'")
            val page = runCatching { app.billPage.html(call.parameters["uuid"].orEmpty()) }.getOrNull()
            if (page == null) call.respondText("<!doctype html><meta charset=utf-8><meta name=viewport content=\"width=device-width\"><p style=\"font-family:sans-serif;padding:20px\">This bill is not available yet. If you just paid, please check again in a few minutes.</p>",
                ContentType.Text.Html, HttpStatusCode.NotFound)
            else call.respondText(page, ContentType.Text.Html)
        }

        // ---- portal pages (static, same origin)
        get("/{path...}") {
            val path = call.request.uri.substringBefore('?').trimStart('/').ifEmpty { "index.html" }
            if (!Regex("^[a-z0-9-]+\\.(html|js|css|png|svg|woff2)$").matches(path)) { call.respondText("Not found", status = HttpStatusCode.NotFound); return@get }
            val bytes = Server::class.java.getResource("/portal/$path")?.readBytes()
            if (bytes == null) { call.respondText("Not found", status = HttpStatusCode.NotFound); return@get }
            call.securityHeaders()
            call.response.header("Content-Security-Policy", "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
            val type = when (path.substringAfterLast('.')) { "html" -> ContentType.Text.Html; "js" -> ContentType.Application.JavaScript; "css" -> ContentType.Text.CSS; "png" -> ContentType.Image.PNG; "woff2" -> ContentType("font", "woff2"); else -> ContentType.Image.SVG }
            call.respondBytes(bytes, type)
        }
    }
    log.info("Tellex cloud ready")
}

object Server

fun main() {
    val cfg = CloudConfig.fromEnv()
    val app = CloudApp(cfg)
    app.db.migrate()
    val bg = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    app.jobs.start(bg)
    app.online.start(bg)
    app.ai.start(bg)
    app.live.listen(bg, cfg)
    embeddedServer(CIO, port = cfg.port, host = "0.0.0.0") { tellex(app) }.start(wait = true)
}
