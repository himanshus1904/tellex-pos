package com.tellex.cloud

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.Base64
import java.util.UUID

/** Settings from the environment. Nothing secret is ever written to logs. */
data class CloudConfig(
    val dbUrl: String,
    val dbUser: String,
    val dbPassword: String,
    val port: Int = 8080,
    /** dev / test print OTPs to the log instead of sending them. Never "dev" in production. */
    val env: String = "prod",
    /** Phone numbers of DineX staff who can open the admin console. */
    val adminPhones: Set<String> = emptySet(),
    /** Secret mixed into OTP and token hashes so a stolen database alone cannot verify guesses. */
    val pepper: String,
    /** Messaging connection for OTP SMS (an HttpProfile as JSON), its key, and the DLT template text with {otp}. */
    val otpProfileJson: String = "",
    val otpKey: String = "",
    val otpSender: String = "",
    val otpEntity: String = "",
    val otpTemplateId: String = "",
    val otpText: String = "{otp} is your DineX login code. It expires in 5 minutes.",
    /** Public address of this server, used in links (e.g. https://pos.example.in). */
    val publicUrl: String = "",
    /** Address of the website (e.g. https://app.example.in); used in device registration links. */
    val webUrl: String = "",
    /** Websites allowed to call this API with cookies (CORS), e.g. https://app.example.in. The webUrl is always allowed. */
    val webOrigins: Set<String> = emptySet(),
    /** Database connections this server keeps open (DINEX_DB_POOL). Keep the total of all servers under Postgres' max_connections. */
    val dbPool: Int = 16,
    /** A test server without SMS shows sign-in codes on screen, so only these invited numbers (and DineX admins) may sign in. */
    val testPhones: Set<String> = emptySet(),
) {
    /** Every origin that may call the API from a browser with credentials. */
    val allowedOrigins: Set<String> get() = (webOrigins + listOfNotNull(webUrl.takeIf { it.isNotBlank() })).map { it.trimEnd('/').lowercase() }.toSet()

    /**
     * Is a browser page at [origin] our website? Yes when it is a configured address, when it is the address the call was
     * made to ([host]), or when it is another address of the same Vercel project: besides https://name.vercel.app Vercel
     * serves a project at https://name-<branch or deployment>-<team>.vercel.app, and people open those from its dashboard.
     * Used for the same-origin guard of cookie calls and the live connection only, never for CORS: the sign-in cookie is
     * SameSite=Strict (not sent from another site, and *.vercel.app sites are all different sites) and the live pass is
     * one-use, so a look-alike project gets nothing from this.
     */
    fun isOurWebsite(origin: String, host: String? = null): Boolean {
        val o = origin.trimEnd('/').lowercase()
        if (o in allowedOrigins) return true
        if (host != null && o.substringAfter("://") == host.lowercase()) return true
        val project = Regex("^https://([a-z0-9][a-z0-9-]*)\\.vercel\\.app$").matchEntire(webUrl.trim().trimEnd('/').lowercase())?.groupValues?.get(1) ?: return false
        return Regex("^https://" + Regex.escape(project) + "-[a-z0-9-]+\\.vercel\\.app$").matches(o)
    }

    /** What a blocked person is told: reloading fixes a stale page, and the right address fixes a wrong one. */
    val blockedMessage: String get() = "Blocked for safety. Reload the page" + (webUrl.takeIf { it.isNotBlank() }?.let { ", or open DineX at ${it.trimEnd('/')}" } ?: "") + "."

    val dev get() = env == "dev" || env == "test"
    /**
     * A test server on the internet (DINEX_ENV=staging): run like production (real keys, https), but with no SMS
     * provider the sign-in code is shown on screen, the website says "Test server", and the test integrator can send
     * pretend Zomato / Swiggy orders. Never for real restaurants.
     */
    val staging get() = env == "staging"
    /** Test tools (sign-in code on screen, test integrator) are on: everywhere except production. */
    val testServer get() = env != "prod"

    companion object {
        fun fromEnv(raw: Map<String, String> = System.getenv()): CloudConfig {
            val e = Env.normalize(raw)   // DINEX_x settings; the older TELLEX_x names still answer
            fun req(k: String) = e[k]?.takeIf { it.isNotBlank() } ?: error("Missing environment variable $k")
            val env = e["DINEX_ENV"] ?: "prod"
            require(env in setOf("prod", "staging", "dev", "test")) { "DINEX_ENV must be prod, staging, dev or test" }
            // test and dev hand out sign-in codes in the answer and use built-in keys: never on a public address
            // (a test server on the internet is "staging", which needs real keys)
            val public = e["DINEX_PUBLIC_URL"].orEmpty()
            if ((env == "dev" || env == "test") && public.isNotBlank() && !Regex("^https?://(localhost|127\\.0\\.0\\.1)(:\\d+)?(/.*)?$").matches(public))
                error("DINEX_ENV=$env is only for this computer, but DINEX_PUBLIC_URL is $public. Use DINEX_ENV=prod on a server (or staging for a test server).")
            val pepper = e["DINEX_PEPPER"]?.takeIf { it.length >= 32 } ?: if (env == "prod" || env == "staging") error("DINEX_PEPPER must be at least 32 characters") else "dev-pepper-not-for-production-0000000000"
            val target = DbAddress.parse(req("DINEX_DB_URL"))
            // DINEX_DB_USER / DINEX_DB_PASSWORD win when set; otherwise the user and password inside a postgres:// address are used
            val dbUser = e["DINEX_DB_USER"]?.takeIf { it.isNotBlank() } ?: target.user ?: error("Missing environment variable DINEX_DB_USER")
            val dbPassword = e["DINEX_DB_PASSWORD"]?.takeIf { it.isNotEmpty() } ?: target.password.orEmpty()
            return CloudConfig(
                dbUrl = target.jdbcUrl, dbUser = dbUser, dbPassword = dbPassword,
                port = e["PORT"]?.toIntOrNull() ?: 8080, env = env,
                adminPhones = e["DINEX_ADMIN_PHONES"].orEmpty().split(',').mapNotNull { Phone.normalize(it.trim()) }.toSet(),   // any format: +91, spaces, 0
                pepper = pepper,
                otpProfileJson = e["DINEX_OTP_PROFILE"].orEmpty(), otpKey = e["DINEX_OTP_KEY"].orEmpty(),
                otpSender = e["DINEX_OTP_SENDER"].orEmpty(), otpEntity = e["DINEX_OTP_ENTITY"].orEmpty(),
                otpTemplateId = e["DINEX_OTP_TEMPLATE_ID"].orEmpty(),
                otpText = e["DINEX_OTP_TEXT"]?.takeIf { "{otp}" in it } ?: "{otp} is your DineX login code. It expires in 5 minutes.",
                publicUrl = e["DINEX_PUBLIC_URL"].orEmpty().trimEnd('/'),
                webUrl = e["DINEX_WEB_URL"].orEmpty().trimEnd('/'),
                dbPool = e["DINEX_DB_POOL"]?.toIntOrNull()?.coerceIn(4, 200) ?: 16,
                testPhones = e["DINEX_TEST_PHONES"].orEmpty().split(',').mapNotNull { Phone.normalize(it.trim()) }.toSet(),
                webOrigins = e["DINEX_WEB_ORIGINS"].orEmpty().split(',').map { it.trim().trimEnd('/') }.filter { it.startsWith("https://") || it.startsWith("http://localhost") }.toSet(),
            )
        }
    }
}

/** Where to connect, and (when the address carries them) as whom. */
data class DbTarget(val jdbcUrl: String, val user: String?, val password: String?)

object DbAddress {
    private const val BAD = "DINEX_DB_URL must look like jdbc:postgresql://host:5432/database or postgres://user:password@host:5432/database"

    /**
     * Accepts the JDBC form, or the postgres://user:password@host:port/database form that managed hosts hand out (the JDBC driver
     * does not read user and password from an address). The address holds a password, so no error ever repeats it.
     */
    fun parse(raw: String): DbTarget {
        val s = raw.trim()
        if (s.startsWith("jdbc:postgresql:")) return DbTarget(s, null, null)
        if (!Regex("^postgres(ql)?://", RegexOption.IGNORE_CASE).containsMatchIn(s)) error(BAD)
        val u = try { java.net.URI(s) } catch (_: java.net.URISyntaxException) { error(BAD) }
        val host = u.host?.takeIf { it.isNotBlank() } ?: error(BAD)
        val database = u.path.orEmpty().trimStart('/').takeIf { it.isNotBlank() && '/' !in it } ?: error(BAD)
        val port = u.port.takeIf { it > 0 } ?: 5432
        val info = u.userInfo                               // already percent-decoded
        val user = info?.substringBefore(':')?.takeIf { it.isNotEmpty() }
        val password = if (info != null && ':' in info) info.substringAfter(':') else null
        val query = u.rawQuery?.takeIf { it.isNotBlank() }
        return DbTarget("jdbc:postgresql://$host:$port/$database" + (query?.let { "?$it" } ?: ""), user, password)
    }
}

/** Superusers and roles with BYPASSRLS skip every row-level-security policy, which would let one restaurant read another's data. */
object RoleCheck {
    fun problem(user: String, superuser: Boolean, bypassRls: Boolean): String? = when {
        superuser -> "The database user \"$user\" is a superuser, so row-level security does not apply to it and restaurants' data would not be kept apart."
        bypassRls -> "The database user \"$user\" has BYPASSRLS, so row-level security does not apply to it and restaurants' data would not be kept apart."
        else -> null
    }
}

/** Who a request acts as; becomes the row-level-security context of its transaction. */
data class Scope(val accountId: UUID? = null, val outletId: UUID? = null, val admin: Boolean = false, val businessId: UUID? = null) {
    companion object { val SYSTEM = Scope(admin = true) }
}

class Db(cfg: CloudConfig) {
    private val log = LoggerFactory.getLogger("db")
    val ds = HikariDataSource(HikariConfig().apply {
        jdbcUrl = cfg.dbUrl; username = cfg.dbUser; password = cfg.dbPassword
        maximumPoolSize = cfg.dbPool; minimumIdle = 2; isAutoCommit = false
        transactionIsolation = "TRANSACTION_READ_COMMITTED"
        connectionTimeout = 10_000; validationTimeout = 3_000; leakDetectionThreshold = 60_000
        poolName = "tellex"
    })

    /**
     * Refuses to go on (when [strict]; otherwise logs a warning) if the database user bypasses row-level security.
     * Tables are FORCE'd, so the table owner is fine; a superuser or BYPASSRLS role is not. Run before the first migration.
     */
    fun requireRowSecurity(strict: Boolean) {
        val problem = ds.connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT current_user, rolsuper, rolbypassrls FROM pg_roles WHERE rolname = current_user").use { r ->
                    if (r.next()) RoleCheck.problem(r.getString(1), r.getBoolean(2), r.getBoolean(3)) else "Could not read the database user's rights."
                }
            }.also { c.rollback() }
        } ?: return
        if (strict) error("$problem Connect as an ordinary role instead (see cloud/README.md, Deploy).")
        log.warn("$problem (allowed here because this is not a production or staging server)")
    }

    /** Applies db/V*.sql once each, in order, inside one transaction per file. */
    fun migrate() {
        ds.connection.use { c ->
            c.createStatement().use { it.execute("CREATE TABLE IF NOT EXISTS schema_migrations (version int PRIMARY KEY, applied_at timestamptz NOT NULL DEFAULT now())") }
            c.commit()
            // one migrator at a time, even with several servers starting together
            c.createStatement().use { it.execute("SELECT pg_advisory_xact_lock(424242)") }
            val done = c.createStatement().use { s -> s.executeQuery("SELECT version FROM schema_migrations").use { r -> buildSet { while (r.next()) add(r.getInt(1)) } } }
            for (v in 1..100) {
                val sql = javaClass.getResource("/db/V${v}__${names[v]}.sql")?.readText() ?: continue
                if (v in done) continue
                log.info("applying migration V$v")
                c.createStatement().use { it.execute(sql) }
                c.prepareStatement("INSERT INTO schema_migrations(version) VALUES (?)").use { it.setInt(1, v); it.executeUpdate() }
            }
            c.commit()
        }
    }

    private val names = mapOf(1 to "init", 2 to "orders", 3 to "online", 4 to "recon", 5 to "dashboard", 6 to "ai", 7 to "tenancy", 8 to "pos", 9 to "backoffice", 10 to "print", 11 to "rewire", 12 to "online_pos", 13 to "messaging", 14 to "payouts", 15 to "drop_sync", 16 to "hardening", 17 to "live_tickets", 18 to "theme")

    /** Runs [block] in one transaction with the row-level-security context of [scope]. */
    suspend fun <T> tx(scope: Scope, block: Tx.() -> T): T = withContext(Dispatchers.IO) {
        ds.connection.use { c ->
            try {
                c.prepareStatement("SELECT set_config('app.account_id', ?, true), set_config('app.outlet_id', ?, true), set_config('app.admin', ?, true), set_config('app.business_id', ?, true)").use { s ->
                    s.setString(1, scope.accountId?.toString().orEmpty()); s.setString(2, scope.outletId?.toString().orEmpty()); s.setString(3, if (scope.admin) "on" else "")
                    s.setString(4, scope.businessId?.toString().orEmpty())
                    s.executeQuery().close()
                }
                val r = Tx(c).block()
                c.commit(); r
            } catch (e: Throwable) {
                runCatching { c.rollback() }; throw e
            }
        }
    }

    fun close() = ds.close()

    /** This server, for [lease]. */
    val holder: String = UUID.randomUUID().toString()

    /**
     * Takes (or renews) the named lease for [seconds] if no other server holds a live one. Background jobs call it
     * before each round, so with several servers only one runs the job, and another takes over within [seconds] if it dies.
     */
    suspend fun lease(name: String, seconds: Int): Boolean = tx(Scope.SYSTEM) {
        one("""INSERT INTO job_leases(name, holder, until) VALUES (?, ?, now() + make_interval(secs => ?))
               ON CONFLICT (name) DO UPDATE SET holder = EXCLUDED.holder, until = EXCLUDED.until
               WHERE job_leases.until < now() OR job_leases.holder = EXCLUDED.holder RETURNING 1""", name, holder, seconds) { true } == true
    }

    /**
     * A limit shared by every server: at most [max] hits per [windowSeconds] for [key] (a fixed window). Returns false
     * once the limit is reached (tries over the limit still count, so hammering does not help).
     */
    suspend fun allow(key: String, max: Int, windowSeconds: Int): Boolean = tx(Scope.SYSTEM) {
        val n = one("""INSERT INTO rate_hits(key, window_start, hits) VALUES (?, to_timestamp(floor(extract(epoch FROM now()) / ?) * ?), 1)
                       ON CONFLICT (key, window_start) DO UPDATE SET hits = rate_hits.hits + 1 RETURNING hits""", key.take(120), windowSeconds, windowSeconds) { it.getInt(1) } ?: 1
        n <= max
    }
}

/** Small JDBC helpers; every value goes through a bound parameter. */
class Tx(val c: Connection) {
    private fun PreparedStatement.bind(args: Array<out Any?>) = args.forEachIndexed { i, a ->
        when (a) {
            null -> setObject(i + 1, null)
            is UUID -> setObject(i + 1, a)
            is Int -> setInt(i + 1, a)
            is Long -> setLong(i + 1, a)
            is Boolean -> setBoolean(i + 1, a)
            is java.time.LocalDate -> setObject(i + 1, a)
            is java.time.Instant -> setTimestamp(i + 1, java.sql.Timestamp.from(a))
            is Json -> { setObject(i + 1, a.text, java.sql.Types.OTHER) }
            is ByteArray -> setBytes(i + 1, a)
            is java.sql.Array -> setArray(i + 1, a)
            else -> setString(i + 1, a.toString())
        }
    }

    /** A JSON value bound as jsonb. */
    class Json(val text: String)

    /** A uuid[] parameter, for `col = ANY(?)`. */
    fun uuids(ids: Collection<UUID>): java.sql.Array = c.createArrayOf("uuid", ids.toTypedArray())

    fun update(sql: String, vararg args: Any?): Int = c.prepareStatement(sql).use { it.bind(args); it.executeUpdate() }
    fun <T> query(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> =
        c.prepareStatement(sql).use { s -> s.bind(args); s.executeQuery().use { r -> buildList { while (r.next()) add(map(r)) } } }
    fun <T> one(sql: String, vararg args: Any?, map: (ResultSet) -> T): T? = query(sql, *args, map = map).firstOrNull()
    fun long(sql: String, vararg args: Any?): Long = one(sql, *args) { it.getLong(1) } ?: 0
    fun batch(sql: String, rows: List<Array<Any?>>): IntArray = c.prepareStatement(sql).use { s -> rows.forEach { s.bind(it); s.addBatch() }; s.executeBatch() }
    fun audit(account: UUID?, outlet: UUID?, action: String, details: String, ip: String) =
        update("INSERT INTO cloud_audit(account_id, outlet_id, action, details, ip) VALUES (?, ?, ?, ?, ?)", account, outlet, action, details.take(2000), ip.take(60))

    /** Audit row with the full actor: website account, or staff member on a device; and the business. */
    fun auditAs(a: Actor, action: String, details: String, outlet: UUID? = a.outletId, business: UUID? = a.businessId) =
        update("INSERT INTO cloud_audit(account_id, outlet_id, business_id, staff_id, device_id, action, details, ip) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            a.accountId, outlet, business, a.staffId, a.deviceId, action, details.take(2000), a.ip.take(60))
}

fun ResultSet.uuid(col: String): UUID? = getObject(col) as UUID?
fun ResultSet.millis(col: String): Long? = getTimestamp(col)?.time

/** Who did something, for the audit log. */
data class Actor(val accountId: UUID? = null, val staffId: UUID? = null, val deviceId: UUID? = null, val businessId: UUID? = null,
                 val outletId: UUID? = null, val name: String = "", val ip: String = "")

object Secrets {
    private val rnd = SecureRandom()
    fun token(bytes: Int = 32): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also { rnd.nextBytes(it) })
    fun sha256(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    fun otp(): String = (rnd.nextInt(900_000) + 100_000).toString()
    fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
