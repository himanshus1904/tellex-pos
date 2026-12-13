package com.tellex.cloud

import com.tellex.pos.integrations.HttpEngine
import com.tellex.pos.integrations.HttpProfile
import com.tellex.pos.integrations.SendContext
import com.tellex.pos.integrations.SendOutcome
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.host
import io.ktor.server.request.httpMethod
import com.tellex.pos.cloudproto.*
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.UUID


data class Me(val id: UUID, val phone: String, val name: String, val admin: Boolean) {
    val scope get() = Scope(accountId = id, admin = false)
    /**
     * Database context for v3 website features. A DineX admin may read any restaurant (support view): their code paths
     * call Tenancy.requireOutlet/requireBusiness first, which audits the look and refuses every change.
     */
    val webScope get() = Scope(accountId = id, admin = admin)
}

/**
 * Mobile-number login with a one-time code. Codes are 6 digits, valid 5 minutes, 5 tries each, stored only as
 * a peppered hash. At most 5 codes per number per 15 minutes and 30 per address per hour.
 */
class Auth(private val db: Db, private val cfg: CloudConfig) {
    private val log = LoggerFactory.getLogger("auth")
    private val transport = SafeHttpTransport()
    private val otpProfile: HttpProfile? = cfg.otpProfileJson.takeIf { it.isNotBlank() }?.let { json.decodeFromString(HttpProfile.serializer(), it) }

    /** Tests, and a test server without an SMS provider, show the sign-in code on screen instead of texting it. */
    val codeOnScreen = cfg.env == "test" || ((cfg.dev || cfg.staging) && otpProfile == null)

    init {
        // a code on screen lets anyone sign in as any number: a test server on the internet keeps a guest list
        if (cfg.staging && codeOnScreen) require(cfg.testPhones.isNotEmpty()) { "DINEX_ENV=staging without an SMS provider needs DINEX_TEST_PHONES (the testers' mobile numbers)" }
        if (cfg.staging) log.warn("TEST SERVER (DINEX_ENV=staging): " + if (codeOnScreen) "sign-in codes are shown on screen" else "sign-in codes are sent by SMS")
        if (!cfg.dev && !cfg.staging) require(otpProfile != null && HttpEngine.validate(otpProfile).isEmpty()) { "DINEX_OTP_PROFILE must be a valid messaging profile in production" }
    }

    companion object {
        const val COOKIE = "dx_portal"
        /** The sign-in cookie before the DineX rename; browsers already signed in still carry it. */
        const val LEGACY_COOKIE = "tlx_portal"
        const val SESSION_DAYS = 30L
        const val OTP_MINUTES = 5L
        const val OTP_PER_DAY = 12L
    }
    /** Sign-in codes DineX sends in an hour, across everyone (DINEX_OTP_HOURLY_MAX); beyond it sign-in waits. */
    private val otpHourly = Env.get("DINEX_OTP_HOURLY_MAX")?.toLongOrNull()?.coerceAtLeast(10) ?: 3000L

    private fun hash(s: String) = Secrets.sha256(cfg.pepper + ":" + s)

    suspend fun requestOtp(raw: String, ip: String): OtpRes {
        val phone = Phone.normalize(raw) ?: throw bad("Enter a valid 10-digit mobile number.", "BAD_PHONE")
        if (cfg.staging && codeOnScreen && phone !in cfg.testPhones && phone !in cfg.adminPhones)
            throw ApiError(HttpStatusCode.Forbidden, "NOT_INVITED", "This is a test server for invited testers only. Ask DineX to add your mobile number.")
        val code = Secrets.otp()
        db.tx(Scope.SYSTEM) {
            val recentPhone = long("SELECT COUNT(*) FROM otp_requests WHERE phone = ? AND created_at > now() - interval '15 minutes'", phone)
            val recentIp = long("SELECT COUNT(*) FROM otp_requests WHERE ip = ? AND created_at > now() - interval '1 hour'", ip)
            if (recentPhone >= 5 || recentIp >= 30) throw ApiError(HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many codes requested. Please wait 15 minutes.")
            // a day's cap per phone (guessing stays hopeless) and an hourly ceiling for all of DineX (SMS cost)
            if (long("SELECT COUNT(*) FROM otp_requests WHERE phone = ? AND created_at > now() - interval '1 day'", phone) >= OTP_PER_DAY)
                throw ApiError(HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many codes for this number today. Please try again tomorrow or contact your Account Manager.")
            if (long("SELECT COUNT(*) FROM otp_requests WHERE created_at > now() - interval '1 hour'") >= otpHourly)
                throw ApiError(HttpStatusCode.ServiceUnavailable, "BUSY", "Sign-in is busy right now. Please try again in a few minutes.")
            val last = one("SELECT EXTRACT(EPOCH FROM now() - created_at) FROM otp_requests WHERE phone = ? ORDER BY id DESC LIMIT 1", phone) { it.getDouble(1) }
            if (last != null && last < 30) throw ApiError(HttpStatusCode.TooManyRequests, "WAIT", "Please wait ${30 - last.toInt()} seconds before asking for another code.")
            update("UPDATE otp_requests SET used = true WHERE phone = ? AND NOT used", phone)
            update("INSERT INTO otp_requests(phone, code_hash, ip, expires_at) VALUES (?, ?, ?, now() + interval '$OTP_MINUTES minutes')", phone, hash("$phone:$code"), ip)
        }
        send(phone, code)
        return OtpRes(true, 30, testCode = code.takeIf { codeOnScreen })
    }

    private suspend fun send(phone: String, code: String) {
        val p = otpProfile
        if (p == null) { if (!codeOnScreen) log.warn("OTP for ${Phone.mask(phone)} (dev only, not sent): $code"); return }
        val o = HttpEngine.send(transport, p, SendContext(apiKey = cfg.otpKey, senderId = cfg.otpSender, entityId = cfg.otpEntity, templateId = cfg.otpTemplateId,
            to = phone, message = cfg.otpText.replace("{otp}", code), params = listOf(code)))
        if (o !is SendOutcome.Sent) {
            log.error("OTP send failed for ${Phone.mask(phone)}: $o")
            throw ApiError(HttpStatusCode.ServiceUnavailable, "OTP_SEND", "Could not send the code right now. Please try again in a minute.")
        }
    }

    suspend fun verify(r: VerifyReq, ip: String, userAgent: String): SessionRes {
        val phone = Phone.normalize(r.phone) ?: throw bad("Enter a valid 10-digit mobile number.", "BAD_PHONE")
        val code = r.code.filter { it.isDigit() }
        if (code.length != 6) throw bad("Enter the 6-digit code.", "BAD_CODE")
        val token = Secrets.token()
        // Step 1 commits on its own: a wrong try must be counted even though the request then fails
        // (a refusal thrown inside the same transaction would roll the count back and allow endless guessing).
        val check = db.tx(Scope.SYSTEM) {
            val row = one("SELECT id, code_hash, attempts FROM otp_requests WHERE phone = ? AND NOT used AND expires_at > now() ORDER BY id DESC LIMIT 1 FOR UPDATE", phone) {
                Triple(it.getLong("id"), it.getString("code_hash"), it.getInt("attempts"))
            } ?: return@tx ApiError(HttpStatusCode.Unauthorized, "CODE_EXPIRED", "The code has expired. Ask for a new one.")
            when {
                row.third >= 5 -> { update("UPDATE otp_requests SET used = true WHERE id = ?", row.first); ApiError(HttpStatusCode.Unauthorized, "CODE_LOCKED", "Too many wrong tries. Ask for a new code.") }
                !Secrets.same(row.second, hash("$phone:$code")) -> {
                    update("UPDATE otp_requests SET attempts = attempts + 1, used = (attempts + 1 >= 5) WHERE id = ?", row.first)
                    audit(null, null, "OTP_WRONG", Phone.mask(phone), ip)
                    ApiError(HttpStatusCode.Unauthorized, "CODE_WRONG", if (row.third >= 4) "Too many wrong tries. Ask for a new code." else "Wrong code. ${4 - row.third} tries left.")
                }
                // single use: marked used in the same transaction that checked it
                else -> { update("UPDATE otp_requests SET used = true WHERE id = ?", row.first); null }
            }
        }
        if (check != null) throw check
        val me = db.tx(Scope.SYSTEM) {
            val name = r.name.trim().take(60)
            val acc = one("SELECT id, name, disabled FROM accounts WHERE phone = ?", phone) { Triple(it.uuid("id")!!, it.getString("name"), it.getBoolean("disabled")) }
                ?: one("INSERT INTO accounts(phone, name) VALUES (?, ?) RETURNING id, name, disabled", phone, name) { Triple(it.uuid("id")!!, it.getString("name"), it.getBoolean("disabled")) }!!
            if (acc.third) throw denied("This account is disabled. Contact your account manager.")
            if (name.isNotEmpty() && acc.second.isEmpty()) update("UPDATE accounts SET name = ? WHERE id = ?", name, acc.first)
            update("INSERT INTO sessions(token_hash, account_id, expires_at, user_agent) VALUES (?, ?, now() + interval '$SESSION_DAYS days', ?)", hash(token), acc.first, userAgent.take(200))
            audit(acc.first, null, "LOGIN", Phone.mask(phone), ip)
            update("UPDATE invites SET accepted_at = now() WHERE phone = ? AND accepted_at IS NULL", phone)
            Me(acc.first, phone, acc.second.ifEmpty { name }, isAdmin(phone))
        }
        return SessionRes(token, AccountDto(me.id.toString(), me.phone, me.name, me.admin))
    }

    /** The signed-in account: Bearer token (app) or the portal cookie (browser, with CSRF checks on writes). */
    suspend fun me(call: ApplicationCall): Me {
        val bearer = call.request.header(HttpHeaders.Authorization)?.takeIf { it.startsWith("Bearer ") }?.removePrefix("Bearer ")?.trim()
        val token = bearer ?: call.request.cookieOr(COOKIE, LEGACY_COOKIE)?.also { checkCsrf(call) } ?: throw unauth()
        if (token.length !in 20..100) throw unauth()
        return db.tx(Scope.SYSTEM) {
            one("""SELECT a.id, a.phone, a.name, a.disabled FROM sessions s JOIN accounts a ON a.id = s.account_id
                   WHERE s.token_hash = ? AND NOT s.revoked AND s.expires_at > now()""", hash(token)) {
                if (it.getBoolean("disabled")) null else Me(it.uuid("id")!!, it.getString("phone"), it.getString("name"), false)
            }?.let { m -> m.copy(admin = isAdmin(m.phone)) }
        } ?: throw unauth()
    }

    /** DineX super admin: listed in platform_admins (managed in the admin console) or in DINEX_ADMIN_PHONES (bootstrap). */
    fun Tx.isAdmin(phone: String): Boolean =
        phone in cfg.adminPhones || one("SELECT 1 FROM platform_admins WHERE phone = ? AND active", phone) { true } == true

    /** Cookie-authenticated writes must come from our own pages (same origin) and carry X-DineX (or the older X-Tellex). */
    private fun checkCsrf(call: ApplicationCall) {
        val m = call.request.httpMethod.value
        if (m == "GET" || m == "HEAD") return
        if (call.request.dxHeader() != "1") throw denied("Blocked for safety. Reload the page.")
        val origin = call.request.header(HttpHeaders.Origin) ?: return
        if (origin.trimEnd('/').lowercase() in cfg.allowedOrigins) return
        val host = origin.substringAfter("://").substringBefore('/')
        if (!host.equals(call.request.host() + (call.request.local.serverPort.takeIf { it != 80 && it != 443 }?.let { ":$it" } ?: ""), true) &&
            !host.equals(call.request.header(HttpHeaders.Host), true)) throw denied("Blocked for safety. Reload the page.")
    }

    suspend fun logout(call: ApplicationCall) {
        val token = call.request.header(HttpHeaders.Authorization)?.removePrefix("Bearer ")?.trim() ?: call.request.cookieOr(COOKIE, LEGACY_COOKIE) ?: return
        db.tx(Scope.SYSTEM) {
            one("UPDATE sessions SET revoked = true WHERE token_hash = ? RETURNING account_id", hash(token)) { it.getObject(1) as java.util.UUID }
                ?.let { with(LiveHub) { cutOffAccount(it) } }   // its open live sockets close (others of the same person reconnect)
        }
    }

    fun deviceTokenHash(t: String) = hash("device:$t")
    fun sessionExpiry(): Instant = Instant.now().plusSeconds(SESSION_DAYS * 86_400)
}
