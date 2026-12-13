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
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.request.httpMethod
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.util.UUID

@Serializable class RenameReq(val name: String)

/** [aiProvider] replaces the configured model (tests use a scripted one). */
class CloudApp(val cfg: CloudConfig, aiProvider: com.tellex.cloud.ai.LlmProvider? = null, aiConfig: com.tellex.cloud.ai.AiConfig? = null) {
    val db = Db(cfg)
    val auth = Auth(db, cfg)
    val billPage = BillPage(db)
    val jobs = Jobs(db, cfg)
    val tenancy = Tenancy(db, cfg)
    val devices = Devices(db, cfg, tenancy)
    val live = LiveHub().also { hub -> devices.onRevoke = { hub.closeDevice(it) } }
    val messages = Messages(db, cfg) { outlet, kind -> jobs.alert(outlet, kind) }
    val pos = PosServices(db, devices, messages, cfg.publicUrl)
    val recon = Recon(db, pos.settlements)
    val online = Online(db, cfg, pos, devices) { outlet, kind -> jobs.alert(outlet, kind) }
    val ai: com.tellex.cloud.ai.Ai = if (aiProvider != null)
        com.tellex.cloud.ai.Ai(db, aiConfig ?: com.tellex.cloud.ai.AiConfig(enabled = true, provider = aiProvider.name), aiProvider,
            com.tellex.cloud.ai.AiTools(db, pos, com.tellex.cloud.ai.HelpIndex.load()), tenancy)
    else com.tellex.cloud.ai.Ai.build(db, aiConfig ?: com.tellex.cloud.ai.AiConfig.fromEnv(dev = cfg.dev), pos, tenancy)
    val trustProxy = Env.get("DINEX_TRUST_PROXY") == "1"
    val otpLimiter = RateLimiter(20, 60_000)
    /** Per device or signed-in person (see [limitKey]); a busy counter makes well under 200 calls a minute. */
    val apiLimiter = RateLimiter(600, 60_000)
    /** Per client address, only against floods: many restaurants can share one address on mobile data. */
    val ipLimiter = RateLimiter(12_000, 60_000)
}

internal fun ApplicationCall.uuidParam(name: String): UUID = runCatching { UUID.fromString(parameters[name]) }.getOrNull() ?: throw notFound()

/** Session cookie for the browser POS (API and website are on the same site, so SameSite=Strict still works). */
private fun ApplicationCall.setCookie(name: String, value: String, maxAgeSeconds: Long?) {
    val secure = request.local.scheme == "https" || request.header("X-Forwarded-Proto") == "https"
    response.header("Set-Cookie", "$name=$value; Path=/" + (maxAgeSeconds?.let { "; Max-Age=$it" } ?: "") + "; HttpOnly; SameSite=Strict" + if (secure) "; Secure" else "")
}

fun Application.dinex(app: CloudApp) {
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
                call.response.header("Access-Control-Allow-Headers", "Content-Type, Authorization, X-DineX, X-DineX-Portal, X-DineX-Web, X-Tellex, X-Tellex-Portal, X-Tellex-Web, X-Staff-Session")
                call.response.header("Access-Control-Max-Age", "600")
                call.respond(HttpStatusCode.NoContent)
                finish()
            }
        }
    }
    routing {
        suspend fun ApplicationCall.limited(block: suspend () -> Any) = handle {
            if (!app.ipLimiter.allow(ip(app.trustProxy)) || !app.apiLimiter.allow(limitKey(app.trustProxy)))
                throw ApiError(HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many requests. Please slow down.")
            block()
        }

        get("/healthz") { call.respondText("ok") }
        // what the website needs to know before sign-in: a test server shows a banner and the sign-in code on screen
        get("/v1/server") {
            call.response.header("Cache-Control", "no-store")
            call.respondText("""{"testServer":${app.cfg.testServer},"codeOnScreen":${app.auth.codeOnScreen}}""", io.ktor.http.ContentType.Application.Json)
        }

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
                if (call.request.dxHeader("-Portal") == "1") {
                    val secure = call.request.local.scheme == "https" || call.request.header("X-Forwarded-Proto") == "https"
                    call.response.header("Set-Cookie", "${Auth.COOKIE}=${r.token}; Path=/; Max-Age=${Auth.SESSION_DAYS * 86_400}; HttpOnly; SameSite=Strict" + if (secure) "; Secure" else "")
                    SessionRes("", r.account).toJson()
                } else r.toJson()
            }
        }
        post("/v1/auth/logout") {
            call.limited {
                app.auth.logout(call)
                // both names: a browser signed in before the rename may still hold the old one
                for (n in listOf(Auth.COOKIE, Auth.LEGACY_COOKIE)) call.response.header("Set-Cookie", "$n=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict")
                Unit
            }
        }

        // ---- account (the website reads its businesses from /v1/businesses)
        get("/v1/me") { call.limited { val me = app.auth.me(call); MeRes(AccountDto(me.id.toString(), me.phone, me.name, me.admin), emptyList()).toJson() } }

        // ---- Zomato / Swiggy: integrator webhook (token in X-DineX-Token (or the older X-Tellex-Token) header or ?token=)
        post("/v1/hooks/{provider}/{outlet}") {
            call.handle {
                val token = call.request.dxHeader("-Token") ?: call.request.queryParameters["token"].orEmpty()
                val provider = call.parameters["provider"].orEmpty(); val outlet = call.uuidParam("outlet"); val ip = call.ip(app.trustProxy)
                // the token first, so a stranger cannot make us read bodies or use up a restaurant's allowance
                if (!app.ipLimiter.allow(ip)) throw ApiError(HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many requests.")
                if (!app.online.hookTokenOk(provider, outlet, token)) {
                    app.otpLimiter.allow("hookfail:$ip"); throw unauth("Bad webhook token.")
                }
                if (!app.db.allow("agghook:$outlet", 1200, 60)) throw ApiError(HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many requests.")
                app.online.webhook(provider, outlet, token, call.body(1024 * 1024))
                Unit
            }
        }
        // ---- SMS / WhatsApp provider: delivery reports and STOP replies (token in ?t= or X-DineX-Token / the older X-Tellex-Token; GET or POST, form or JSON)
        route("/v1/hooks/msg/{outlet}/{kind}") {
            suspend fun ApplicationCall.msgHook() = handle {
                val outlet = uuidParam("outlet")
                val token = request.dxHeader("-Token") ?: request.queryParameters["t"].orEmpty()
                // the token first: only the restaurant's own provider counts against its allowance
                if (!app.ipLimiter.allow(ip(app.trustProxy))) throw ApiError(HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many requests.")
                if (!app.messages.inboundTokenOk(outlet, token)) throw unauth("Bad token.")
                if (!app.db.allow("msghook:$outlet", 600, 60)) throw ApiError(HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many requests.")
                val fields = HashMap<String, String>()
                request.queryParameters.entries().forEach { (k, v) -> if (k != "t") v.firstOrNull()?.let { fields[k] = it.take(500) } }
                val ct = request.header("Content-Type").orEmpty()
                val text = if (request.httpMethod == io.ktor.http.HttpMethod.Post) body(256 * 1024) else ""
                if (ct.startsWith("application/x-www-form-urlencoded"))
                    io.ktor.http.parseQueryString(text).entries().forEach { (k, v) -> v.firstOrNull()?.let { fields[k] = it.take(500) } }
                val n = app.messages.inbound(outlet, parameters["kind"].orEmpty(), token, fields, if (ct.startsWith("application/x-www-form-urlencoded")) "" else text)
                mapOf("ok" to "true", "applied" to n.toString()).toJson()
            }
            get { call.msgHook() }
            post { call.msgHook() }
        }
        // ---- AI Assistant (add-on). Answers stream as text/event-stream; refusals are normal JSON errors.
        // the AI assistant: the website (an account, for a business) and the apps (the staff member signed in on a device)
        post("/v1/businesses/{bid}/ai/chat") {
            call.limited { val me = app.auth.me(call); val p = app.ai.prepareWeb(me, call.uuidParam("bid"), call.receiveJson(16_384)); app.ai.stream(call, p); Streamed }
        }
        post("/v1/businesses/{bid}/ai/feedback") { call.limited { val me = app.auth.me(call); app.ai.feedback(me.webScope, "acct:${me.id}", call.receiveJson(4096)) } }
        post("/v1/pos/ai/chat") {
            call.limited { val who = com.tellex.cloud.pos.Who.OnDevice(app.devices.staff(call, call.ip(app.trustProxy))); val p = app.ai.prepareStaff(who, call.receiveJson(16_384)); app.ai.stream(call, p); Streamed }
        }
        post("/v1/pos/ai/feedback") {
            call.limited { val who = com.tellex.cloud.pos.Who.OnDevice(app.devices.staff(call, call.ip(app.trustProxy))); app.ai.feedback(who.scope, "staff:${who.staffId}", call.receiveJson(4096)) }
        }

        // ---- v3 businesses, onboarding, outlet profile and settings (website)
        get("/v1/businesses") { call.limited { app.tenancy.mine(app.auth.me(call)).toJson() } }
        post("/v1/signup") { call.limited { app.tenancy.signup(app.auth.me(call), call.receiveJson(4096), call.ip(app.trustProxy)).toJson() } }
        post("/v1/businesses/{id}/outlets") { call.limited { "{\"id\":\"${app.tenancy.addOutlet(app.auth.me(call), call.uuidParam("id"), call.receiveJson(4096), call.ip(app.trustProxy))}\"}" } }
        get("/v1/businesses/{id}/members") { call.limited { app.tenancy.members(app.auth.me(call), call.uuidParam("id")).toJson() } }
        post("/v1/businesses/{id}/members") { call.limited { app.tenancy.saveMember(app.auth.me(call), call.uuidParam("id"), call.receiveJson(4096), call.ip(app.trustProxy)) } }
        delete("/v1/businesses/{id}/members/{phone}") { call.limited { app.tenancy.removeMember(app.auth.me(call), call.uuidParam("id"), call.parameters["phone"].orEmpty(), call.ip(app.trustProxy)) } }
        get("/v1/businesses/{id}/theme") { call.limited { app.tenancy.theme(app.auth.me(call), call.uuidParam("id")).toJson() } }
        put("/v1/businesses/{id}/theme") { call.limited { app.tenancy.setTheme(app.auth.me(call), call.uuidParam("id"), call.receiveJson<com.tellex.pos.cloudproto.ThemeReq>(256), call.ip(app.trustProxy)).toJson() } }
        delete("/v1/businesses/{id}/theme") { call.limited { app.tenancy.setTheme(app.auth.me(call), call.uuidParam("id"), null, call.ip(app.trustProxy)).toJson() } }
        post("/v1/businesses/{id}/theme/preview") { call.limited { app.tenancy.themePreview(app.auth.me(call), call.uuidParam("id"), call.receiveJson(256)).toJson() } }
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
                if (call.request.dxHeader("-Web") == "1") { call.setCookie(Devices.DEVICE_COOKIE, r.token, 400L * 86_400); DeviceRegisterRes(r.deviceId, "", r.kind, r.label, r.outletId, r.outletName, r.businessId, r.businessName, r.server).toJson() }
                else r.toJson()
            }
        }
        get("/v1/device/hello2") {
            call.limited {
                val ip = call.ip(app.trustProxy)
                val dev = app.devices.device(call, ip)
                val staff = if (call.request.header(Devices.STAFF_HEADER) != null || call.request.cookieOr(Devices.STAFF_COOKIE, Devices.LEGACY_STAFF_COOKIE) != null) runCatching { app.devices.staff(call, ip) }.getOrNull() else null
                call.request.queryParameters["pending"]?.toIntOrNull()?.let { app.devices.setPending(dev, it) }
                app.devices.hello(dev, staff).toJson()
            }
        }
        get("/v1/device/staff") { call.limited { app.devices.staffList(app.devices.device(call, call.ip(app.trustProxy))).toJson() } }
        post("/v1/device/login") {
            call.limited {
                val ip = call.ip(app.trustProxy)
                val r = app.devices.login(app.devices.device(call, ip), call.receiveJson(1024), ip)
                if (call.request.dxHeader("-Web") == "1") { call.setCookie(Devices.STAFF_COOKIE, r.token, null); StaffLoginRes("", r.staff, r.perms, r.idleMinutes).toJson() }
                else r.toJson()
            }
        }
        post("/v1/device/logout") { call.limited { app.devices.logout(call); if (call.request.cookieOr(Devices.STAFF_COOKIE, Devices.LEGACY_STAFF_COOKIE) != null) for (n in listOf(Devices.STAFF_COOKIE, Devices.LEGACY_STAFF_COOKIE)) call.setCookie(n, "", 0); Unit } }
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

        // ---- v3 DineX super admin
        get("/v1/admin/businesses") { call.limited { app.tenancy.adminList(app.auth.me(call), call.request.queryParameters["status"]).toJson() } }
        post("/v1/admin/businesses") { call.limited { "{\"id\":\"${app.tenancy.adminCreate(app.auth.me(call), call.receiveJson(4096), call.ip(app.trustProxy))}\"}" } }
        post("/v1/admin/businesses/{id}/status") { call.limited { app.tenancy.adminSetStatus(app.auth.me(call), call.uuidParam("id"), call.receiveJson(4096), call.ip(app.trustProxy)) } }
        post("/v1/admin/outlets/{id}/plan") { call.limited { app.tenancy.adminSetOutlet(app.auth.me(call), call.uuidParam("id"), call.receiveJson(4096), call.ip(app.trustProxy)) } }
        get("/v1/admin/admins") { call.limited { app.tenancy.admins(app.auth.me(call)).toJson() } }
        post("/v1/admin/admins") { call.limited { app.tenancy.addAdmin(app.auth.me(call), call.receiveJson(1024), call.ip(app.trustProxy)) } }
        delete("/v1/admin/admins/{phone}") { call.limited { app.tenancy.removeAdmin(app.auth.me(call), call.parameters["phone"].orEmpty(), call.ip(app.trustProxy)) } }
        get("/v1/admin/settings") { call.limited { app.tenancy.platformSettings(app.auth.me(call)).toJson() } }
        post("/v1/admin/settings") { call.limited { app.tenancy.savePlatformSettings(app.auth.me(call), call.receiveJson(1024), call.ip(app.trustProxy)) } }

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

        get("/b/{uuid}/theme.css") {
            call.securityHeaders(cache = "public, max-age=300")
            val css = runCatching { app.billPage.themeCss(call.parameters["uuid"].orEmpty()) }.getOrElse { Theme.css(Theme.default.tokens) }
            call.respondText(css, ContentType.Text.CSS)
        }

        // ---- the API's own address: the bill page's stylesheet, and a plain answer for anything else
        get("/bill.css") {
            val bytes = Server::class.java.getResource("/portal/bill.css")!!.readBytes()
            call.securityHeaders(cache = "public, max-age=3600")
            call.respondBytes(bytes, ContentType.Text.CSS)
        }
        get("/") { call.respondText("DineX API", ContentType.Text.Plain) }
    }
    log.info("DineX cloud ready")
}

object Server

fun main() {
    val cfg = CloudConfig.fromEnv()
    val app = CloudApp(cfg)
    app.db.requireRowSecurity(strict = cfg.env == "prod" || cfg.env == "staging")
    app.db.migrate()
    val bg = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    app.jobs.start(bg)
    app.online.start(bg)
    app.messages.start(bg)
    app.ai.start(bg)
    app.live.listen(bg, cfg)
    embeddedServer(CIO, port = cfg.port, host = "0.0.0.0") { dinex(app) }.start(wait = true)
}
