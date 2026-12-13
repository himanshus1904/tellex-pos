package com.tellex.cloud

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll

import com.tellex.cloud.pos.Who
import com.tellex.cloud.pos.authorize
import com.tellex.cloud.pos.checkRequestId
import com.tellex.cloud.pos.lockRequest
import com.tellex.cloud.pos.notify
import com.tellex.cloud.pos.posAudit
import com.tellex.cloud.pos.requireRead
import com.tellex.cloud.pos.systemTill
import com.tellex.cloud.pos.tillOf
import com.tellex.cloud.pos.variants
import com.tellex.pos.cloudproto.AggActionReq
import com.tellex.pos.cloudproto.AggActionRes
import com.tellex.pos.cloudproto.AggCallDto
import com.tellex.pos.cloudproto.AggEventDto
import com.tellex.pos.cloudproto.AggItem
import com.tellex.pos.cloudproto.AggOption
import com.tellex.pos.cloudproto.AggOrderDto
import com.tellex.pos.cloudproto.ChannelReq
import com.tellex.pos.cloudproto.ChannelRes
import com.tellex.pos.cloudproto.CheckRes
import com.tellex.pos.cloudproto.OnlineWaiting
import com.tellex.pos.cloudproto.OnlineBoard
import com.tellex.pos.cloudproto.OnlineDetail
import com.tellex.pos.cloudproto.StoreToggleReq
import com.tellex.pos.core.Perm
import com.tellex.pos.core.PosError
import com.tellex.pos.core.PriceSet
import com.tellex.pos.integrations.HeaderKV
import com.tellex.pos.integrations.HttpMethod
import com.tellex.pos.integrations.HttpRequest
import com.tellex.pos.integrations.HttpResponse
import com.tellex.pos.integrations.HttpTransport
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToLong

/** TELLEX_SECRET_KEY: 32 bytes as base64, in the standard or the URL-safe alphabet, with or without "=" padding (hosts that generate secrets differ). */
internal fun decodeSecretKey(text: String): ByteArray {
    val bytes = try { Base64.getDecoder().decode(text.trim().replace('-', '+').replace('_', '/')) } catch (_: IllegalArgumentException) { error("TELLEX_SECRET_KEY must be base64") }
    require(bytes.size == 32) { "TELLEX_SECRET_KEY must be 32 bytes (base64)" }
    return bytes
}

/** Encrypts integrator secrets at rest with TELLEX_SECRET_KEY (32 bytes, base64). Dev/test derive a key from the pepper. */
class SecretBoxServer(cfg: CloudConfig) {
    private val key: SecretKeySpec = run {
        val env = System.getenv("TELLEX_SECRET_KEY")
        val bytes = when {
            !env.isNullOrBlank() -> decodeSecretKey(env)
            cfg.dev -> java.security.MessageDigest.getInstance("SHA-256").digest(("secretbox:" + cfg.pepper).toByteArray())
            else -> error("TELLEX_SECRET_KEY is required in production")
        }
        SecretKeySpec(bytes, "AES")
    }
    private val rnd = java.security.SecureRandom()
    /**
     * [owner] names what the secret belongs to ("agg:<outlet>", "msg:<outlet>:SMS") and is bound into the encryption,
     * so a sealed key copied to another outlet's row does not open there.
     */
    fun seal(s: String, owner: String): String {
        if (s.isEmpty()) return ""
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)); updateAAD(owner.toByteArray()) }
        return Base64.getEncoder().encodeToString(iv + c.doFinal(s.toByteArray()))
    }
    fun open(s: String, owner: String): String {
        if (s.isEmpty()) return ""
        val b = Base64.getDecoder().decode(s)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, b, 0, 12)); updateAAD(owner.toByteArray()) }
        return String(c.doFinal(b, 12, b.size - 12))
    }
}

/** What an integrator webhook means for us. */
sealed interface Inbound {
    class NewOrder(val order: AggOrderDto, val integratorId: String) : Inbound
    /** Status / rider / cancellation news about an order we have. */
    class Update(val platform: String, val externalId: String, val integratorId: String, val state: String?, val riderName: String = "", val riderPhone: String = "",
        val riderStatus: String = "", val reason: String = "") : Inbound
    object Ignore : Inbound
}

data class Channel(val outletId: UUID, val provider: String, val apiBase: String, val username: String, val secret: String, val storeRef: String,
    val autoAccept: Boolean, val autoAcceptSecs: Int, val escalateSecs: Int, val prepMinutes: Int, val enabled: Boolean)

/** One integrator. Parsing is defensive: missing fields fall back, the raw payload is always kept. */
interface Adapter {
    fun parse(body: JsonObject): Inbound
    /** Calls the integrator. Returns null on success or an error message; [retry] tells whether trying again can help. */
    suspend fun call(t: HttpTransport, ch: Channel, action: String, integratorId: String, payload: JsonObject): Pair<String?, Boolean>
    /** A harmless signed-in call, for "Test connection". Null when the integrator accepted the keys. */
    suspend fun check(t: HttpTransport, ch: Channel): String?
}

private fun JsonElement?.str(): String = (this as? JsonPrimitive)?.content.orEmpty()
private fun JsonObject.path(vararg p: String): JsonElement? { var e: JsonElement? = this; for (k in p) e = (e as? JsonObject)?.get(k); return e }
/** Rupees (number or string, possibly with decimals) to paise. */
private fun JsonElement?.paise(): Long = this.str().toDoubleOrNull()?.takeIf { it.isFinite() }?.let { (it * 100).roundToLong() } ?: 0L

private fun platformOf(s: String) = when {
    s.contains("zomato", true) -> "ZOMATO"
    s.contains("swiggy", true) -> "SWIGGY"
    else -> "OTHER"
}

/**
 * UrbanPiper Hub (public docs: api-docs.urbanpiper.com/downstream). Field names follow their documented order relay and
 * status endpoints; they MUST be checked against real sandbox payloads before go-live. Everything unknown is kept raw.
 */
class UrbanPiperAdapter : Adapter {
    override fun parse(body: JsonObject): Inbound {
        val order = body["order"] as? JsonObject
        if (order != null && body["customer"] != null && order["items"] != null) {
            val d = order["details"] as? JsonObject ?: JsonObject(emptyMap())
            val ext = (d["ext_platforms"] as? JsonArray)?.firstOrNull() as? JsonObject
            val platform = platformOf(ext?.get("name").str().ifEmpty { d["channel"].str() })
            val externalId = ext?.get("id").str().ifEmpty { d["id"].str() }
            val items = (order["items"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { i ->
                AggItem(i["merchant_id"].str().ifEmpty { i["id"].str() }, i["title"].str(), i["quantity"].str().toDoubleOrNull()?.toInt() ?: 1, i["price"].paise(),
                    (i["options_to_add"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { o -> AggOption(o["merchant_id"].str().ifEmpty { o["id"].str() }, o["title"].str(), o["price"].paise()) },
                    i["instructions"].str())
            }
            val c = body["customer"] as? JsonObject
            val addr = (c?.get("address") as? JsonObject)?.let { a -> listOf("line_1", "line_2", "sub_locality", "city").map { a[it].str() }.filter { it.isNotBlank() }.joinToString(", ") }.orEmpty()
            return Inbound.NewOrder(
                AggOrderDto(0, platform, externalId, "NEW", c?.get("name").str(), c?.get("phone").str(), addr, d["instructions"].str(), items,
                    d["order_subtotal"].paise(), d["discount"].paise(), 0, d["total_charges"].paise(), 0, d["total_taxes"].paise(), d["order_total"].paise(),
                    if (((order["payment"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("option").str().contains("cash", true)) "COD" else "PREPAID"),
                d["id"].str(),
            )
        }
        // status / rider / cancellation callbacks
        val id = body.path("order_id").str().ifEmpty { body.path("order", "id").str() }
        if (id.isNotEmpty()) {
            val st = body["new_state"].str().ifEmpty { body["status"].str() }
            val state = when {
                st.equals("Cancelled", true) -> "CANCELLED"
                st.equals("Completed", true) -> "COMPLETED"
                st.equals("Dispatched", true) -> "DISPATCHED"
                else -> null
            }
            val rider = body["delivery_info"] as? JsonObject
            return Inbound.Update("", "", id, state, rider?.path("delivery_person_details", "name").str().orEmpty(), rider?.path("delivery_person_details", "phone").str().orEmpty(),
                rider?.get("current_state").str().orEmpty(), body["message"].str())
        }
        return Inbound.Ignore
    }

    private fun auth(ch: Channel) = listOf(HeaderKV("Authorization", "apikey ${ch.username}:${ch.secret}"), HeaderKV("Content-Type", "application/json"))

    override suspend fun call(t: HttpTransport, ch: Channel, action: String, integratorId: String, payload: JsonObject): Pair<String?, Boolean> {
        val (method, path, body) = when (action) {
            "ACCEPT" -> Triple(HttpMethod.POST, "/external/api/v1/orders/$integratorId/status/", buildJsonObject {
                put("new_status", "Acknowledged"); put("message", "Accepted"); put("extra", buildJsonObject { put("prep_time_mins", payload["prepMinutes"].str().toIntOrNull() ?: ch.prepMinutes) }) })
            "REJECT" -> Triple(HttpMethod.POST, "/external/api/v1/orders/$integratorId/status/", buildJsonObject { put("new_status", "Cancelled"); put("message", payload["reason"].str().ifEmpty { "Rejected by restaurant" }) })
            "READY" -> Triple(HttpMethod.POST, "/external/api/v1/orders/$integratorId/status/", buildJsonObject { put("new_status", "Food Ready"); put("message", "Food ready") })
            "STORE" -> Triple(HttpMethod.POST, "/hub/api/v1/location/", buildJsonObject {
                put("location_ref_id", ch.storeRef); put("action", if (payload["open"].str() == "true") "enable" else "disable")
                payload["platform"].str().takeIf { it != "" && it != "ALL" }?.let { put("platforms", JsonArray(listOf(JsonPrimitive(it.lowercase())))) } })
            "ITEMS" -> Triple(HttpMethod.POST, "/hub/api/v1/items/", buildJsonObject { put("location_ref_id", ch.storeRef); put("item_ref_ids", payload["refs"] ?: JsonArray(emptyList())); put("action", if (payload["available"].str() == "true") "enable" else "disable") })
            "MENU" -> Triple(HttpMethod.POST, "/external/api/v1/inventory/locations/${ch.storeRef}/", upCatalogue(payload))
            else -> return "Unknown action $action" to false
        }
        return send(t, method, ch.apiBase.trimEnd('/') + path, auth(ch), body)
    }

    override suspend fun check(t: HttpTransport, ch: Channel): String? =
        send(t, HttpMethod.GET, ch.apiBase.trimEnd('/') + "/hub/api/v1/location/?location_ref_id=" + java.net.URLEncoder.encode(ch.storeRef, "UTF-8"), auth(ch), null).first
}

/**
 * Tellex generic format: the integrator (or a test harness) posts an [AggOrderDto]-shaped JSON. We call back with a
 * Bearer secret: POST {apiBase}/orders/{integratorId}/status {"status", "reason", "prepMinutes"}, POST /store, POST /items,
 * POST /menu (one call per platform, with "platform"), and GET /ping to test the connection.
 */
class GenericAdapter : Adapter {
    override fun parse(body: JsonObject): Inbound {
        if (body["items"] != null) {
            // our own id and state are not the integrator's to send; everything else follows AggOrderDto
            val o = json.decodeFromJsonElement(AggOrderDto.serializer(), buildJsonObject { body.forEach { (k, v) -> put(k, v) }; put("id", 0); put("state", "NEW") })
            return Inbound.NewOrder(AggOrderDto(0, platformOf(o.platform), o.externalId, "NEW", o.customerName, o.customerPhone, o.address, o.note, o.items, o.subtotal,
                o.discount, o.platformDiscount, o.packaging, o.delivery, o.taxes, o.total, o.paymentMode, acceptBy = o.acceptBy), body["integratorId"].str().ifEmpty { o.externalId })
        }
        val ext = body["externalId"].str()
        if (ext.isNotEmpty()) return Inbound.Update(platformOf(body["platform"].str()), ext, body["integratorId"].str(), body["state"].str().ifEmpty { null },
            body["riderName"].str(), body["riderPhone"].str(), body["riderStatus"].str(), body["reason"].str())
        return Inbound.Ignore
    }

    private fun auth(ch: Channel) = listOf(HeaderKV("Authorization", "Bearer ${ch.secret}"), HeaderKV("Content-Type", "application/json"))

    override suspend fun call(t: HttpTransport, ch: Channel, action: String, integratorId: String, payload: JsonObject): Pair<String?, Boolean> {
        val path = when (action) {
            "STORE" -> "/store"; "ITEMS" -> "/items"; "MENU" -> "/menu"
            "ACCEPT", "REJECT", "READY" -> "/orders/$integratorId/status"
            else -> return "Unknown action $action" to false
        }
        val body = buildJsonObject { put("status", action); payload.forEach { (k, v) -> put(k, v) } }
        return send(t, HttpMethod.POST, ch.apiBase.trimEnd('/') + path, auth(ch), body)
    }

    override suspend fun check(t: HttpTransport, ch: Channel): String? = send(t, HttpMethod.GET, ch.apiBase.trimEnd('/') + "/ping", auth(ch), null).first
}

/**
 * Test servers only (TELLEX_ENV=staging/dev): a pretend integrator for trying the whole flow without a real account.
 * Orders come from the website's "Send test order" button; every call back to the "platform" succeeds at once.
 */
class TestAdapter : Adapter {
    private val generic = GenericAdapter()
    override fun parse(body: JsonObject): Inbound = generic.parse(body)
    override suspend fun call(t: HttpTransport, ch: Channel, action: String, integratorId: String, payload: JsonObject): Pair<String?, Boolean> = null to false
    override suspend fun check(t: HttpTransport, ch: Channel): String? = null
}

/** Our catalogue (see [Online.catalogue]) in UrbanPiper's inventory shape. To be verified against their sandbox. */
private fun upCatalogue(c: JsonObject): JsonObject = buildJsonObject {
    put("flush_items", false)
    put("platform", c["platform"].str().lowercase())
    put("categories", JsonArray((c["categories"] as? JsonArray).orEmpty().map { e -> val o = e.jsonObject
        buildJsonObject { put("ref_id", o["ref"]!!); put("name", o["name"]!!); put("sort_order", o["sort"] ?: JsonPrimitive(0)); put("active", true) } }))
    put("items", JsonArray((c["items"] as? JsonArray).orEmpty().map { e -> val o = e.jsonObject
        buildJsonObject { put("ref_id", o["ref"]!!); put("title", o["name"]!!); put("price", JsonPrimitive((o["price"].str().toLongOrNull() ?: 0) / 100.0))
            put("category_ref_ids", JsonArray(listOf(o["category"] ?: JsonPrimitive("")))); put("food_type", if (o["veg"].str() == "true") "1" else "2")
            put("available", o["available"] ?: JsonPrimitive(true)); put("current_stock", -1) } }))
    put("option_groups", JsonArray((c["groups"] as? JsonArray).orEmpty().map { e -> val o = e.jsonObject
        buildJsonObject { put("ref_id", o["ref"]!!); put("title", o["name"]!!); put("min_selectable", o["min"] ?: JsonPrimitive(0)); put("max_selectable", o["max"] ?: JsonPrimitive(1))
            put("item_ref_ids", o["items"] ?: JsonArray(emptyList())); put("active", true) } }))
    put("options", JsonArray((c["options"] as? JsonArray).orEmpty().map { e -> val o = e.jsonObject
        buildJsonObject { put("ref_id", o["ref"]!!); put("title", o["name"]!!); put("price", JsonPrimitive((o["price"].str().toLongOrNull() ?: 0) / 100.0))
            put("opt_grp_ref_ids", JsonArray(listOf(o["group"] ?: JsonPrimitive("")))); put("available", o["available"] ?: JsonPrimitive(true)) } }))
}

private suspend fun send(t: HttpTransport, m: HttpMethod, url: String, h: List<HeaderKV>, body: JsonObject?): Pair<String?, Boolean> = try {
    val r: HttpResponse = t.execute(HttpRequest(m, url, h, body?.toString()?.toByteArray(), if (body == null) null else "application/json"))
    when {
        r.code in 200..299 -> null to false
        r.code == 401 || r.code == 403 -> "The integrator refused the keys (HTTP ${r.code}). Check the user name and key." to false
        r.code == 408 || r.code == 429 || r.code >= 500 -> "Integrator busy (HTTP ${r.code})" to true
        else -> "Integrator refused (HTTP ${r.code}): ${r.body.take(160)}" to false
    }
} catch (e: java.io.IOException) { "Network: ${(e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName).take(100)}" to true }

/**
 * Inside a menu change's transaction: tell the platforms an item is on or off (the same switch as "out of stock" at the
 * counter). Nothing is queued when the outlet has no live Zomato / Swiggy connection.
 */
internal fun Tx.queueItemToggle(outlet: UUID, itemIds: Collection<UUID>, available: Boolean, actor: String) {
    if (itemIds.isEmpty()) return
    val live = one("""SELECT 1 FROM outlet_channels c JOIN outlets o ON o.id = c.outlet_id WHERE c.outlet_id = ? AND c.enabled
                      AND ? = ANY(string_to_array(replace(o.addons, ' ', ''), ','))""", outlet, Online.ADDON) { true } == true
    if (!live) return
    val codes = query("SELECT code FROM menu_items WHERE id = ANY(?) ORDER BY code", uuids(itemIds)) { it.getString(1) }
    if (codes.isEmpty()) return
    update("INSERT INTO agg_outbox(outlet_id, action, payload, actor) VALUES (?, 'ITEMS', ?, ?)", outlet,
        Tx.Json(buildJsonObject { put("available", available); put("refs", JsonArray(codes.map { JsonPrimitive(it) })) }.toString()), actor.take(60))
}

/**
 * Zomato / Swiggy through the restaurant's own integrator account. An incoming order is saved before the webhook is
 * answered and rings every counter; accepting it creates the POS order and its KOTs in the same transaction, marking it
 * ready (or the rider picking it up) bills it as paid online. Calls to the integrator go through a retried outbox.
 * [alerts] is told (outlet, kind) for owner alerts: ORDER_WAITING, CHANNEL_FAILED.
 */
class Online(
    private val db: Db, private val cfg: CloudConfig, private val pos: PosServices, private val devices: Devices,
    private val alerts: suspend (UUID, String) -> Unit = { _, _ -> },
) {
    private val log = LoggerFactory.getLogger("online")
    private val box = SecretBoxServer(cfg)
    var transport: HttpTransport = SafeHttpTransport()
    private val adapters: Map<String, Adapter> = buildMap {
        put("URBANPIPER", UrbanPiperAdapter()); put("GENERIC", GenericAdapter())
        if (cfg.testServer) put(TEST, TestAdapter())
    }

    companion object {
        const val ADDON = "ONLINE"
        /** The pretend integrator of test servers, and the mark on its orders' ids (kept out of payout checks). */
        const val TEST = "TEST"
        const val TEST_PREFIX = "TEST-"
        val PLATFORMS = listOf("ZOMATO", "SWIGGY")
        val STATES = setOf("NEW", "ACCEPTED", "REJECTED", "READY", "DISPATCHED", "COMPLETED", "CANCELLED", "TIMED_OUT")
        private val FINAL = setOf("REJECTED", "COMPLETED", "CANCELLED", "TIMED_OUT")
        /** Which actions are allowed from which state. */
        val NEXT = mapOf("ACCEPT" to setOf("NEW"), "REJECT" to setOf("NEW"), "READY" to setOf("ACCEPTED"))
        val TARGET = mapOf("ACCEPT" to "ACCEPTED", "REJECT" to "REJECTED", "READY" to "READY")
        private val backoff = longArrayOf(5, 15, 30, 60, 120, 300, 600)
        private const val BILL_FAILED = "Could not bill: "
        private val storeMap = MapSerializer(String.serializer(), Boolean.serializer())
        fun platformName(p: String) = when (p) { "ZOMATO" -> "Zomato"; "SWIGGY" -> "Swiggy"; else -> "Online" }
    }

    private fun Tx.channel(outlet: UUID): Channel? = one("SELECT * FROM outlet_channels WHERE outlet_id = ?", outlet) {
        Channel(outlet, it.getString("provider"), it.getString("api_base"), it.getString("username"), box.open(it.getString("secret_enc"), "agg:$outlet"), it.getString("store_ref"),
            it.getBoolean("auto_accept"), it.getInt("auto_accept_secs"), it.getInt("escalate_secs"), it.getInt("prep_minutes"), it.getBoolean("enabled"))
    }

    private fun Tx.addonOn(outlet: UUID): Boolean =
        one("SELECT addons FROM outlets WHERE id = ?", outlet) { r -> ADDON in r.getString(1).split(',').map { it.trim() } } == true

    private fun addonRequired() = ApiError(HttpStatusCode.PaymentRequired, "ADDON_REQUIRED", "Zomato / Swiggy orders are an add-on. Contact your Account Manager to activate it.")

    /** The outlet's live connection, or a clear refusal (add-on off, not connected, switched off). */
    private fun Tx.liveChannel(outlet: UUID): Channel {
        if (!addonOn(outlet)) throw addonRequired()
        val ch = channel(outlet) ?: throw bad("Zomato / Swiggy is not connected for this outlet. Connect it in Integrations on the website.")
        if (!ch.enabled) throw bad("Zomato / Swiggy is switched off for this outlet.")
        return ch
    }

    private fun Tx.event(outlet: UUID, orderId: Long, kind: String, actor: String = "", details: String = "", requestId: String = "") =
        update("INSERT INTO agg_events(outlet_id, order_id, kind, actor, details, request_id) VALUES (?, ?, ?, ?, ?, ?)",
            outlet, orderId, kind, actor.take(60), details.take(300), requestId)

    private fun Tx.businessOf(outlet: UUID): UUID = one("SELECT business_id FROM outlets WHERE id = ?", outlet) { it.uuid("business_id")!! } ?: throw notFound()

    // ---------------------------------------------------------------- set-up (website)

    private fun hookUrl(provider: String, outlet: UUID) = "${cfg.publicUrl}/v1/hooks/${provider.lowercase()}/$outlet"

    private fun channelRes(r: java.sql.ResultSet, outlet: UUID, token: String? = null) = ChannelRes(
        r.getString("provider"), r.getString("api_base"), r.getString("username"), r.getString("secret_enc").isNotEmpty(), r.getString("store_ref"),
        r.getBoolean("auto_accept"), r.getInt("auto_accept_secs"), r.getInt("escalate_secs"), r.getInt("prep_minutes"), r.getBoolean("enabled"),
        r.getString("status"), r.getString("status_msg"), hookUrl(r.getString("provider"), outlet), token,
        runCatching { json.decodeFromString(storeMap, r.getString("store_open")) }.getOrDefault(emptyMap()),
        r.getTimestamp("menu_pushed_at")?.time, r.getTimestamp("checked_at")?.time,
    )

    suspend fun channel(who: Who): ChannelRes? = db.tx(who.scope) {
        who.requireRead()
        one("SELECT * FROM outlet_channels WHERE outlet_id = ?", who.outletId) { channelRes(it, who.outletId) }
    }

    /** Owner only. A new connection (or "new webhook token") returns the token once; only its hash is kept. */
    suspend fun saveChannel(who: Who.OnWeb, r: ChannelReq): ChannelRes {
        if (who.role != "OWNER") throw denied("Only the owner can connect Zomato / Swiggy.")
        if (r.provider !in adapters.keys) throw bad("Choose the integrator.")
        val test = r.provider == TEST
        val base = if (test) "https://test.invalid" else r.apiBase.trim().trimEnd('/')
        if (base.isEmpty()) throw bad("Enter the integrator's address.")
        if (!base.startsWith("https://") && !cfg.dev) throw bad("The integrator address must start with https://")
        if (base.length > 200 || runCatching { java.net.URI(base).host }.getOrNull().isNullOrBlank()) throw bad("Check the integrator address.")
        if (r.storeRef.isBlank() && !test) throw bad("Enter this outlet's store ID at the integrator.")
        if (r.autoAcceptSecs !in 15..600 || r.escalateSecs !in 10..600 || r.prepMinutes !in 5..120) throw bad("Check the times: auto-accept 15–600 s, alert 10–600 s, preparation 5–120 min.")
        val outlet = who.outletId
        val token = Secrets.token(24)
        return db.tx(who.scope) {
            if (!addonOn(outlet)) throw addonRequired()
            val exists = long("SELECT COUNT(*) FROM outlet_channels WHERE outlet_id = ?", outlet) > 0
            if (!exists && r.secret.isNullOrBlank() && !test) throw bad("Enter the integrator key.")
            val newToken = !exists || r.rotateWebhookToken
            update("""INSERT INTO outlet_channels(outlet_id, provider, api_base, username, secret_enc, store_ref, hook_token_hash, auto_accept, auto_accept_secs, escalate_secs, prep_minutes, enabled)
                      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                      ON CONFLICT (outlet_id) DO UPDATE SET provider = EXCLUDED.provider, api_base = EXCLUDED.api_base, username = EXCLUDED.username,
                        secret_enc = CASE WHEN ? THEN EXCLUDED.secret_enc ELSE outlet_channels.secret_enc END, store_ref = EXCLUDED.store_ref,
                        hook_token_hash = CASE WHEN ? THEN EXCLUDED.hook_token_hash ELSE outlet_channels.hook_token_hash END,
                        auto_accept = EXCLUDED.auto_accept, auto_accept_secs = EXCLUDED.auto_accept_secs, escalate_secs = EXCLUDED.escalate_secs,
                        prep_minutes = EXCLUDED.prep_minutes, enabled = EXCLUDED.enabled, updated_at = now(),
                        status = CASE WHEN outlet_channels.api_base <> EXCLUDED.api_base OR ? THEN 'NOT_CHECKED' ELSE outlet_channels.status END""",
                outlet, r.provider, base, r.username.trim().take(80), box.seal(r.secret?.trim().orEmpty().take(500), "agg:$outlet"), r.storeRef.trim().take(80), Secrets.sha256("hook:" + token),
                r.autoAccept, r.autoAcceptSecs, r.escalateSecs, r.prepMinutes, r.enabled, !r.secret.isNullOrBlank(), newToken, !r.secret.isNullOrBlank())
            audit(who.accountId, outlet, "CHANNEL_SAVE", "${r.provider} store=${r.storeRef.take(40)} enabled=${r.enabled} autoAccept=${r.autoAccept}/${r.autoAcceptSecs}s secret=${!r.secret.isNullOrBlank()} newToken=$newToken", who.actor.ip)
            notify(outlet, "online")
            one("SELECT * FROM outlet_channels WHERE outlet_id = ?", outlet) { channelRes(it, outlet, if (newToken) token else null) }!!
        }
    }

    /** "Test connection": one signed-in call to the integrator, now. The result is kept as the connection's status. */
    suspend fun check(who: Who): CheckRes {
        if (!who.has(Perm.MANAGE_MASTERS)) throw denied("Only an owner or manager can test the connection.")
        if (!db.allow("aggcheck:${who.outletId}", 10, 60)) throw ApiError(io.ktor.http.HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many checks. Please wait a minute.")
        val ch = db.tx(who.scope) { if (!addonOn(who.outletId)) throw addonRequired(); channel(who.outletId) } ?: throw bad("Save the connection first.")
        val adapter = adapters[ch.provider] ?: throw bad("Unknown integrator.")
        val err = adapter.check(transport, ch)
        db.tx(who.scope) {
            update("UPDATE outlet_channels SET status = ?, status_msg = ?, checked_at = now() WHERE outlet_id = ?", if (err == null) "OK" else "FAILED", err.orEmpty().take(300), who.outletId)
            notify(who.outletId, "online")
        }
        return CheckRes(err == null, err ?: "Connected. The integrator accepted the keys.")
    }

    // ---------------------------------------------------------------- webhook

    /**
     * Saves the order before answering (the integrator retries until we answer 2xx, and duplicates are ignored),
     * so an order acknowledged by us can never be lost. Kept fast: no calls out from here.
     */
    /** The webhook's token, checked before its body is read (a stranger's call costs one indexed lookup). */
    suspend fun hookTokenOk(provider: String, outlet: UUID, token: String): Boolean {
        if (token.length < 20 || adapters[provider.uppercase()] == null) return false
        val hash = db.tx(Scope.SYSTEM) {
            one("SELECT hook_token_hash FROM outlet_channels WHERE outlet_id = ? AND enabled AND provider = ?", outlet, provider.uppercase()) { it.getString(1) }
        } ?: return false
        return Secrets.same(hash, Secrets.sha256("hook:$token"))
    }

    suspend fun webhook(provider: String, outlet: UUID, token: String, body: String): Int {
        val adapter = adapters[provider.uppercase()] ?: throw notFound()
        val row = db.tx(Scope.SYSTEM) {
            one("SELECT hook_token_hash, provider FROM outlet_channels WHERE outlet_id = ? AND enabled", outlet) { it.getString(1) to it.getString(2) }
                ?.let { Triple(it.first, it.second, addonOn(outlet)) }
        }
        if (row == null || row.second != provider.uppercase() || token.length < 20 || !Secrets.same(row.first, Secrets.sha256("hook:$token"))) throw unauth("Bad webhook token.")
        if (!row.third) throw addonRequired()
        val raw = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: throw bad("Not JSON.")
        return when (val m = runCatching { adapter.parse(raw) }.getOrElse { throw bad("Unreadable order.") }) {
            is Inbound.NewOrder -> { ingestNew(outlet, m, raw); 200 }
            is Inbound.Update -> { ingestUpdate(outlet, m); 200 }
            Inbound.Ignore -> 200
        }
    }

    /** Saves a new order (a repeat of one already saved is ignored) and rings the counters. Returns its id when new. */
    private suspend fun ingestNew(outlet: UUID, m: Inbound.NewOrder, raw: JsonObject): Long? = db.tx(Scope(outletId = outlet)) {
        val o = m.order
        if (o.externalId.isBlank() || o.externalId.length > 80 || o.items.isEmpty()) throw bad("Order without id or items.")
        val acceptBy = o.acceptBy?.let { Instant.ofEpochMilli(it) }?.takeIf { it.isAfter(Instant.now()) && it.isBefore(Instant.now().plusSeconds(3600)) }
            ?: Instant.now().plusSeconds(5 * 60)
        val id = one("""INSERT INTO agg_orders(outlet_id, platform, external_id, integrator_id, state, order_json, raw, accept_by)
                        VALUES (?, ?, ?, ?, 'NEW', ?, ?, ?) ON CONFLICT (outlet_id, platform, external_id) DO NOTHING RETURNING id""",
            outlet, o.platform, o.externalId, m.integratorId.take(80), Tx.Json(json.encodeToString(AggOrderDto.serializer(), o)), Tx.Json(raw.toString()), acceptBy) { it.getLong(1) }
        if (id != null) {
            event(outlet, id, "RECEIVED", platformName(o.platform), "${o.externalId.take(40)} total=${o.total} items=${o.items.sumOf { it.qty }}")
            notify(outlet, "online")
        }
        id
    }

    /** The platform's news about an order (cancelled, rider, delivered), then the POS order is brought in line. */
    private suspend fun ingestUpdate(outlet: UUID, m: Inbound.Update) {
        val aggId = db.tx(Scope(outletId = outlet)) {
            val r = one("SELECT id, state, platform FROM agg_orders WHERE outlet_id = ? AND ((integrator_id <> '' AND integrator_id = ?) OR (platform = ? AND external_id = ?)) ORDER BY id LIMIT 1 FOR UPDATE",
                outlet, m.integratorId, m.platform, m.externalId) { Triple(it.getLong(1), it.getString(2), it.getString(3)) } ?: return@tx null
            val newState = m.state?.takeIf { it in STATES && r.second !in FINAL && it != r.second }
            update("""UPDATE agg_orders SET state = COALESCE(?, state),
                        order_json = order_json || jsonb_build_object('riderName', ?::text, 'riderPhone', ?::text, 'riderStatus', ?::text, 'cancelReason', ?::text),
                        updated_at = now() WHERE id = ?""", newState, m.riderName.take(60), m.riderPhone.take(20), m.riderStatus.take(30), m.reason.take(200), r.first)
            event(outlet, r.first, "UPDATE_" + (newState ?: "INFO"), platformName(r.third), "${m.riderStatus} ${m.reason}".trim())
            notify(outlet, "online")
            r.first.takeIf { newState != null }
        }
        if (aggId != null) followUp(outlet, aggId)
    }

    // ---------------------------------------------------------------- test servers: pretend orders

    private suspend fun testChannel(who: Who.OnWeb) {
        if (!cfg.testServer) throw notFound()
        if (!who.has(Perm.MANAGE_MASTERS)) throw denied("Only an owner or manager can send test orders.")
        if (!db.allow("aggtest:${who.outletId}", 30, 60)) throw ApiError(io.ktor.http.HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many test orders. Please wait a minute.")
        val ok = db.tx(who.scope) {
            if (!addonOn(who.outletId)) throw addonRequired()
            one("SELECT provider = ? AND enabled FROM outlet_channels WHERE outlet_id = ?", TEST, who.outletId) { it.getBoolean(1) } == true
        }
        if (!ok) throw bad("Connect the Test integrator first (Zomato / Swiggy setup), and keep it switched on.")
    }

    /**
     * A pretend Zomato or Swiggy order of 1–3 items from this outlet's menu at that platform's prices, saved exactly as
     * a real one: the counters ring, and accepting it makes the POS order and KOT.
     */
    suspend fun testOrder(who: Who.OnWeb, platform: String): Long {
        val p = platform.uppercase().takeIf { it in PLATFORMS } ?: throw bad("Choose Zomato or Swiggy.")
        testChannel(who)
        val menu = db.tx(who.scope) { catalogue(who.outletId, businessOf(who.outletId), p) }
        val rnd = java.security.SecureRandom()
        val pick = (menu["items"] as JsonArray).map { it as JsonObject }
            .filter { it["available"].str() == "true" && it["price"].str().toLongOrNull()?.let { v -> v > 0 } == true }
            .shuffled(rnd).take(1 + rnd.nextInt(3))
        if (pick.isEmpty()) throw bad("Add a few items with a price to the menu first.")
        val items = pick.map { AggItem(it["ref"].str(), it["name"].str(), 1 + rnd.nextInt(2), it["price"].str().toLong()) }
        val subtotal = items.sumOf { it.unitPrice * it.qty }
        val packaging = 2_000L
        val taxes = (subtotal + packaging) * 5 / 100
        val ext = TEST_PREFIX + (100_000 + rnd.nextInt(900_000))
        val o = AggOrderDto(0, p, ext, "NEW", customerName = "Test customer", address = "Test address (not a real order)", note = "Test order",
            items = items, subtotal = subtotal, packaging = packaging, taxes = taxes, total = subtotal + packaging + taxes, paymentMode = "PREPAID",
            acceptBy = System.currentTimeMillis() + 5 * 60_000)
        val raw = buildJsonObject { put("test", true); put("order", json.encodeToJsonElement(AggOrderDto.serializer(), o)) }
        return ingestNew(who.outletId, Inbound.NewOrder(o, ext), raw) ?: throw bad("Please try again.")
    }

    /** What the platform would say next about a test order: rider picked it up, delivered, or the customer cancelled. */
    suspend fun testUpdate(who: Who.OnWeb, aggId: Long, state: String) {
        if (state !in setOf("DISPATCHED", "COMPLETED", "CANCELLED")) throw bad("Choose picked up, delivered or cancelled.")
        testChannel(who)
        val (platform, ext) = db.tx(who.scope) {
            one("SELECT platform, external_id FROM agg_orders WHERE id = ? AND outlet_id = ?", aggId, who.outletId) { it.getString(1) to it.getString(2) }
        } ?: throw notFound()
        if (!ext.startsWith(TEST_PREFIX)) throw bad("Only test orders can be changed this way.")
        ingestUpdate(who.outletId, Inbound.Update(platform, ext, ext, state, riderName = if (state == "CANCELLED") "" else "Test rider",
            riderStatus = when (state) { "DISPATCHED" -> "picked up"; "COMPLETED" -> "delivered"; else -> "" },
            reason = if (state == "CANCELLED") "Cancelled by the customer (test)" else ""))
    }

    /**
     * Brings the POS order in line with the platform: cancelled there → cancel the KOTs (with "do not cook" slips);
     * ready / picked up / delivered → bill it as paid online. Runs in its own transaction so a refusal (e.g. the day
     * is not started) never loses the platform's news; the reason is shown to staff and the watcher tries again.
     */
    private suspend fun followUp(outlet: UUID, aggId: Long) {
        try {
            db.tx(Scope(outletId = outlet)) {
                val (state, platform, reason) = one("SELECT state, platform, order_json->>'cancelReason' AS reason FROM agg_orders WHERE id = ? AND outlet_id = ? FOR UPDATE", aggId, outlet) {
                    Triple(it.getString("state"), it.getString("platform"), it.getString("reason").orEmpty())
                } ?: return@tx
                val orderId = one("SELECT id FROM orders WHERE agg_order_id = ?", aggId) { it.uuid("id")!! } ?: return@tx
                val till = systemTill(outlet, businessOf(outlet), platformName(platform))
                when (state) {
                    "CANCELLED", "TIMED_OUT", "REJECTED" -> {
                        val why = (if (state == "TIMED_OUT") "Timed out on ${platformName(platform)}" else "Cancelled on ${platformName(platform)}") +
                            reason.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty() + " - do not cook"
                        when (with(pos.orders) { cancelOnline(till, orderId, why) }) {
                            "CANCELLED" -> event(outlet, aggId, "POS_CANCELLED", platformName(platform), why)
                            "BILLED", "SETTLED" -> if (update("UPDATE agg_orders SET issue = ? WHERE id = ? AND issue NOT LIKE 'Cancelled after billing%'",
                                    "Cancelled after billing on ${platformName(platform)}. Check the bill; cancel it if the platform will not pay.", aggId) > 0)
                                event(outlet, aggId, "NEEDS_REVIEW", "", "cancelled after billing")
                        }
                    }
                    "READY", "DISPATCHED", "COMPLETED" -> with(pos.billing) { settleOnline(till, orderId, "agg-bill-$aggId") }?.let { bill ->
                        update("UPDATE agg_orders SET issue = '' WHERE id = ? AND issue LIKE ?", aggId, "$BILL_FAILED%")
                        event(outlet, aggId, "BILLED", platformName(platform), bill.toString())
                    }
                }
                notify(outlet, "online")
            }
        } catch (e: PosError) {
            db.tx(Scope(outletId = outlet)) {
                if (update("UPDATE agg_orders SET issue = ? WHERE id = ? AND issue <> ?", (BILL_FAILED + e.msg.en).take(300), aggId, (BILL_FAILED + e.msg.en).take(300)) > 0) {
                    event(outlet, aggId, "BILL_FAILED", "", e.msg.en)
                    notify(outlet, "online")
                }
            }
        }
    }

    // ---------------------------------------------------------------- reading

    private val ORDER_SQL = """SELECT a.*, o.id AS pos_id, o.order_no, b.id AS bill_id, b.bill_label
        FROM agg_orders a LEFT JOIN orders o ON o.agg_order_id = a.id LEFT JOIN bills b ON b.id = o.bill_id AND b.status <> 'VOID'"""

    private fun dto(r: java.sql.ResultSet): AggOrderDto {
        val o = json.decodeFromString(AggOrderDto.serializer(), r.getString("order_json"))
        return AggOrderDto(r.getLong("id"), o.platform, o.externalId, r.getString("state"), o.customerName, o.customerPhone, o.address, o.note, o.items, o.subtotal, o.discount,
            o.platformDiscount, o.packaging, o.delivery, o.taxes, o.total, o.paymentMode, r.getTimestamp("received_at").time, r.getTimestamp("accept_by")?.time,
            o.prepMinutes, r.getString("acted_by"), o.riderName, o.riderPhone, o.riderStatus, o.cancelReason, r.getTimestamp("updated_at").time,
            r.getString("issue"), r.uuid("pos_id")?.toString().orEmpty(), r.getLong("order_no"), r.uuid("bill_id")?.toString().orEmpty(), r.getString("bill_label").orEmpty())
    }

    /**
     * For a counter (app or browser) and the website: the connection and the orders to act on, newest first, plus the
     * last 6 hours' finished ones. A counter asking marks new orders as seen (the watcher then knows a person was told).
     */
    suspend fun board(who: Who): OnlineBoard = db.tx(who.scope) {
        who.requireRead()
        val outlet = who.outletId
        val ch = one("SELECT * FROM outlet_channels WHERE outlet_id = ?", outlet) { channelRes(it, outlet) }
        val on = addonOn(outlet)
        if (ch == null || !on) return@tx OnlineBoard(connected = false)
        val orders = query("""$ORDER_SQL WHERE a.outlet_id = ? AND a.received_at > now() - interval '2 days'
                              AND (a.state IN ('NEW', 'ACCEPTED', 'READY', 'DISPATCHED') OR a.updated_at > now() - interval '6 hours' OR a.issue <> '')
                              ORDER BY (a.state = 'NEW') DESC, a.received_at DESC LIMIT 200""", outlet) { dto(it) }
        if (who is Who.OnDevice) orders.filter { it.state == "NEW" }.forEach { o ->
            if (update("UPDATE agg_orders SET device_got_at = now() WHERE id = ? AND device_got_at IS NULL", o.id) > 0) event(outlet, o.id, "SEEN", who.name)
        }
        OnlineBoard(true, ch.enabled, ch.autoAccept, ch.prepMinutes, ch.storeOpen, ch.status, ch.statusMsg, orders, provider = ch.provider)
    }

    /**
     * How many new orders wait for an answer: for a counter's alarm, which must ring even on the PIN screen (no staff
     * signed in), so it needs only the device. Says nothing about the orders themselves.
     */
    suspend fun waiting(outlet: UUID): OnlineWaiting = db.tx(Scope(outletId = outlet)) {
        if (!addonOn(outlet)) return@tx OnlineWaiting()
        one("""SELECT COUNT(*) AS n, MIN(a.received_at) AS oldest, MIN(a.accept_by) AS accept_by FROM agg_orders a
               JOIN outlet_channels c ON c.outlet_id = a.outlet_id AND c.enabled
               WHERE a.outlet_id = ? AND a.state = 'NEW' AND a.received_at > now() - interval '2 hours'""", outlet) {
            OnlineWaiting(it.getInt("n"), it.getTimestamp("oldest")?.time, it.getTimestamp("accept_by")?.time)
        } ?: OnlineWaiting()
    }

    /** The website's order list over a period (most recent first). */
    suspend fun history(who: Who, from: Instant, to: Instant): List<AggOrderDto> = db.tx(who.scope) {
        who.requireRead()
        query("$ORDER_SQL WHERE a.outlet_id = ? AND a.received_at >= ? AND a.received_at < ? ORDER BY a.received_at DESC LIMIT 500", who.outletId, from, to) { dto(it) }
    }

    private fun call(r: java.sql.ResultSet) = AggCallDto(r.getLong("id"), r.getObject("order_id") as Long?, r.getString("action"), r.getString("status"), r.getInt("attempts"),
        r.getString("last_error"), r.getTimestamp("created_at").time, r.getTimestamp("done_at")?.time, r.getString("actor"))

    /** One order with its timeline, the calls made for it and exactly what the integrator sent (for disputes). */
    suspend fun detail(who: Who, id: Long): OnlineDetail = db.tx(who.scope) {
        who.requireRead()
        val (o, raw) = one("$ORDER_SQL WHERE a.id = ? AND a.outlet_id = ?", id, who.outletId) { dto(it) to it.getString("raw") } ?: throw notFound("Order not found.")
        OnlineDetail(o,
            query("SELECT at, kind, actor, details FROM agg_events WHERE order_id = ? AND outlet_id = ? ORDER BY id", id, who.outletId) {
                AggEventDto(it.getTimestamp("at").time, it.getString("kind"), it.getString("actor"), it.getString("details"))
            },
            query("SELECT * FROM agg_outbox WHERE order_id = ? AND outlet_id = ? ORDER BY id", id, who.outletId) { call(it) },
            raw.take(200_000))
    }

    /** Calls to the integrator of the last 7 days, failed ones first. */
    suspend fun calls(who: Who): List<AggCallDto> = db.tx(who.scope) {
        who.requireRead()
        query("""SELECT * FROM agg_outbox WHERE outlet_id = ? AND created_at > now() - interval '7 days'
                 ORDER BY (status = 'FAILED') DESC, id DESC LIMIT 200""", who.outletId) { call(it) }
    }

    /** Tries a failed call again (e.g. after the keys were fixed). */
    suspend fun retryCall(who: Who, callId: Long) = db.tx(who.scope) {
        if (!who.has(Perm.MANAGE_MASTERS)) throw denied("Only an owner or manager can retry calls.")
        if (update("UPDATE agg_outbox SET status = 'PENDING', attempts = 0, next_at = now(), last_error = '' WHERE id = ? AND outlet_id = ? AND status = 'FAILED'", callId, who.outletId) == 0)
            throw bad("This call is not failed.")
        audit(who.accountId, who.outletId, "ONLINE_CALL_RETRY", "call=$callId", who.actor.ip)
        notify(who.outletId, "online")
    }

    // ---------------------------------------------------------------- actions

    /**
     * Accept / reject / ready from any counter, the browser counter or the website ([who]), or by Tellex itself when
     * auto-accept is on ([who] null). Accepting creates the POS order and KOTs; ready bills it as paid online; both in
     * the same transaction as the state change, so the platform is never told something the restaurant did not do.
     * Repeats are harmless: [AggActionReq.requestId] answers a retry once; an order already in the wanted state returns
     * that state; another final state is reported ("already accepted by …").
     */
    suspend fun act(who: Who?, outlet: UUID, aggId: Long, r: AggActionReq): AggActionRes {
        val target = TARGET[r.action] ?: throw bad("Unknown action.")
        if (r.action == "REJECT" && r.reason.isBlank()) throw bad("Choose a reason to reject.")
        val rid = r.requestId.trim()
        if (rid.isNotEmpty()) checkRequestId(rid)
        val perm = if (r.action == "REJECT") Perm.REJECT_ONLINE_ORDER else Perm.ACCEPT_ONLINE_ORDER
        return db.tx(who?.scope ?: Scope(outletId = outlet)) {
            if (rid.isNotEmpty()) {
                lockRequest(outlet, "agg:$rid")
                if (one("SELECT 1 FROM agg_events WHERE outlet_id = ? AND request_id = ?", outlet, rid) { true } == true)
                    return@tx AggActionRes(one("SELECT state FROM agg_orders WHERE id = ? AND outlet_id = ?", aggId, outlet) { it.getString(1) } ?: throw notFound("Order not found."))
            }
            if (who != null) authorize(devices, who, perm, r.approval)
            val (state, actedBy) = one("SELECT state, acted_by FROM agg_orders WHERE id = ? AND outlet_id = ? FOR UPDATE", aggId, outlet) { it.getString(1) to it.getString(2) }
                ?: throw notFound("Order not found.")
            if (state == target) return@tx AggActionRes(state)
            if (state !in NEXT.getValue(r.action))
                throw ApiError(HttpStatusCode.Conflict, "STATE", when (state) {
                    "ACCEPTED" -> "Already accepted by $actedBy."; "REJECTED" -> "Already rejected by $actedBy."; "TIMED_OUT" -> "The platform timed this order out."
                    "CANCELLED" -> "The customer or platform cancelled this order."; "NEW" -> "Accept this order first."; else -> "This order is ${state.lowercase()}."
                })
            val ch = liveChannel(outlet)
            val name = (who?.name?.ifBlank { null } ?: if (who == null) "Auto-accept" else "Owner").take(60)
            val till = if (who != null) tillOf(devices, who) else systemTill(outlet, businessOf(outlet), "Auto-accept")
            val dto = one("SELECT order_json FROM agg_orders WHERE id = ?", aggId) { json.decodeFromString(AggOrderDto.serializer(), it.getString(1)) }!!
            val prep = if (r.prepMinutes in 5..120) r.prepMinutes else ch.prepMinutes
            var issue: String? = null
            when (r.action) {
                "ACCEPT" -> {
                    val (_, unmatched) = with(pos.orders) { placeOnline(till, dto, aggId, "agg-kot-$aggId") }
                    if (unmatched.isNotEmpty()) issue = "Not on the menu (check the item codes sent to ${platformName(dto.platform)}): ${unmatched.joinToString()}".take(300)
                }
                "READY" -> one("SELECT id FROM orders WHERE agg_order_id = ?", aggId) { it.uuid("id")!! }?.let { orderId ->
                    with(pos.billing) { settleOnline(till, orderId, "agg-bill-$aggId") }?.let { event(outlet, aggId, "BILLED", name, it.toString()) }
                }
            }
            update("""UPDATE agg_orders SET state = ?, acted_by = CASE WHEN ? = 'READY' THEN acted_by ELSE ? END, acted_at = now(),
                        order_json = order_json || jsonb_build_object('prepMinutes', ?::int), issue = COALESCE(?, issue), updated_at = now() WHERE id = ?""",
                target, r.action, name, prep, issue, aggId)
            event(outlet, aggId, r.action, name, if (r.action == "REJECT") r.reason.take(200) else "prep=$prep", rid)
            update("INSERT INTO agg_outbox(outlet_id, order_id, action, payload, actor) VALUES (?, ?, ?, ?, ?)", outlet, aggId, r.action,
                Tx.Json(buildJsonObject { put("prepMinutes", prep); put("reason", r.reason.take(200)) }.toString()), name)
            notify(outlet, "online")
            AggActionRes(target)
        }
    }

    /** Pause or resume taking orders on one platform (or both). Pausing needs the reject permission. */
    suspend fun toggleStore(who: Who, r: StoreToggleReq) {
        val platforms = when (r.platform) { "ALL" -> PLATFORMS; in PLATFORMS -> listOf(r.platform); else -> throw bad("Choose Zomato, Swiggy or both.") }
        db.tx(who.scope) {
            authorize(devices, who, if (r.open) Perm.ACCEPT_ONLINE_ORDER else Perm.REJECT_ONLINE_ORDER, r.approval)
            liveChannel(who.outletId)
            val now = one("SELECT store_open FROM outlet_channels WHERE outlet_id = ? FOR UPDATE", who.outletId) { runCatching { json.decodeFromString(storeMap, it.getString(1)) }.getOrDefault(emptyMap()) }.orEmpty()
            val next = now + platforms.associateWith { r.open }
            update("UPDATE outlet_channels SET store_open = ? WHERE outlet_id = ?", Tx.Json(json.encodeToString(storeMap, next)), who.outletId)
            update("INSERT INTO agg_outbox(outlet_id, action, payload, actor) VALUES (?, 'STORE', ?, ?)", who.outletId,
                Tx.Json(buildJsonObject { put("open", r.open); put("platform", r.platform) }.toString()), who.name.take(60))
            posAudit(who, if (r.open) "STORE_RESUME" else "STORE_PAUSE", "outlet", who.outletId, r.platform)
            notify(who.outletId, "online")
        }
    }

    /**
     * The outlet's menu as sold online: the shared menu with this outlet's overrides, each platform at its own price.
     * Item codes are the references the platform sends back with each order (so orders map to our items). An item with
     * sizes is listed at 0 with a required "Size" group carrying the size prices; add-on groups follow.
     */
    internal fun Tx.catalogue(outlet: UUID, business: UUID, platform: String): JsonObject {
        val cats = query("SELECT id, name, sort_order FROM menu_categories WHERE business_id = ? AND active ORDER BY sort_order, name", business) {
            Triple(it.uuid("id")!!, it.getString("name"), it.getInt("sort_order"))
        }
        class Item(val id: UUID, val code: String, val name: String, val cat: UUID, val veg: Boolean, val prices: PriceSet, val available: Boolean)
        val items = query("""
            SELECT i.id, i.code, i.name, i.category_id, i.is_veg, COALESCE(s.available, true) AS available,
                   COALESCE(s.price_dine_in, i.price_dine_in) AS p_dine, COALESCE(s.price_takeaway, i.price_takeaway) AS p_take,
                   COALESCE(s.price_delivery, i.price_delivery) AS p_del, COALESCE(s.price_swiggy, i.price_swiggy) AS p_swg, COALESCE(s.price_zomato, i.price_zomato) AS p_zom
            FROM menu_items i JOIN menu_categories c ON c.id = i.category_id LEFT JOIN outlet_item_settings s ON s.item_id = i.id AND s.outlet_id = ?
            WHERE i.business_id = ? AND i.active AND c.active AND NOT COALESCE(s.hidden, false) ORDER BY c.sort_order, i.sort_order, i.name""", outlet, business) {
            fun n(c: String) = it.getObject(c)?.let { _ -> it.getLong(c) }
            Item(it.uuid("id")!!, it.getString("code"), it.getString("name"), it.uuid("category_id")!!, it.getBoolean("is_veg"),
                PriceSet(it.getLong("p_dine"), n("p_take"), n("p_del"), n("p_swg"), n("p_zom")), it.getBoolean("available"))
        }
        val ids = items.map { it.id }
        val sizes = variants(outlet, ids)
        val links = if (ids.isEmpty()) emptyList() else query("""SELECT l.item_id, g.id, g.name, g.min_select, g.max_select FROM item_addon_groups l JOIN addon_groups g ON g.id = l.group_id
                                     WHERE l.item_id = ANY(?) AND g.active AND g.business_id = ? ORDER BY l.sort_order, g.id""", uuids(ids), business) {
            listOf(it.uuid("item_id")!!, it.uuid("id")!!, it.getString("name"), it.getInt("min_select"), it.getInt("max_select"))
        }
        val groupIds = links.map { it[1] as UUID }.toSet()
        val addons = if (groupIds.isEmpty()) emptyList() else query("SELECT id, group_id, name, price FROM addons WHERE group_id = ANY(?) AND active ORDER BY sort_order, name", uuids(groupIds)) {
            listOf(it.uuid("id")!!, it.uuid("group_id")!!, it.getString("name"), it.getLong("price"))
        }
        val code = items.associate { it.id to it.code }
        val usedCats = items.map { it.cat }.toSet()
        return buildJsonObject {
            put("platform", platform)
            put("categories", JsonArray(cats.filter { it.first in usedCats }.map { c -> buildJsonObject { put("ref", "C${c.first}"); put("name", c.second); put("sort", c.third) } }))
            put("items", JsonArray(items.map { i -> buildJsonObject {
                put("ref", i.code); put("name", i.name); put("category", "C${i.cat}")
                put("price", if (sizes[i.id].isNullOrEmpty()) i.prices.forType(platform) else 0L); put("veg", i.veg); put("available", i.available)
            } }))
            put("groups", JsonArray(sizes.filterValues { it.isNotEmpty() }.map { (itemId, _) -> buildJsonObject {
                put("ref", "S$itemId"); put("name", "Size"); put("min", 1); put("max", 1); put("items", JsonArray(listOfNotNull(code[itemId]).map { JsonPrimitive(it) }))
            } } + links.groupBy { it[1] as UUID }.map { (gid, rows) -> buildJsonObject {
                put("ref", "G$gid"); put("name", rows.first()[2] as String); put("min", rows.first()[3] as Int); put("max", rows.first()[4] as Int)
                put("items", JsonArray(rows.mapNotNull { code[it[0] as UUID] }.distinct().map { JsonPrimitive(it) }))
            } }))
            put("options", JsonArray(sizes.values.flatten().map { v -> buildJsonObject {
                put("ref", "V${v.id}"); put("name", v.name); put("group", "S${v.itemId}"); put("price", v.prices.forType(platform)); put("available", v.sellable)
            } } + addons.map { a -> buildJsonObject {
                put("ref", "A${a[0]}"); put("name", a[2] as String); put("group", "G${a[1]}"); put("price", a[3] as Long); put("available", true)
            } }))
        }
    }

    /** Queues the outlet's menu for the integrator: one call per platform, each with that platform's prices. */
    suspend fun pushMenu(who: Who): Int = db.tx(who.scope) {
        authorize(devices, who, Perm.MANAGE_MASTERS, null)
        liveChannel(who.outletId)
        val biz = businessOf(who.outletId)
        val menus = PLATFORMS.map { catalogue(who.outletId, biz, it) }
        val n = (menus.first()["items"] as JsonArray).size
        if (n == 0) throw bad("There are no items on sale at this outlet yet.")
        menus.forEach { update("INSERT INTO agg_outbox(outlet_id, action, payload, actor) VALUES (?, 'MENU', ?, ?)", who.outletId, Tx.Json(it.toString()), who.name.take(60)) }
        update("UPDATE outlet_channels SET menu_pushed_at = now() WHERE outlet_id = ?", who.outletId)
        posAudit(who, "MENU_PUSH", "outlet", who.outletId, "$n items to ${PLATFORMS.joinToString()}")
        notify(who.outletId, "online")
        n
    }

    // ---------------------------------------------------------------- background work (one server at a time)

    fun start(scope: CoroutineScope) {
        scope.launch { while (true) { runCatching { if (db.lease("online-outbox", 30)) drainOutbox() }.onFailure { log.error("outbox", it) }; delay(2_000) } }
        scope.launch { while (true) { runCatching { if (db.lease("online-watch", 30)) watch() }.onFailure { log.error("watch", it) }; delay(5_000) } }
    }

    /** Sends queued integrator calls; retried with growing gaps; a failure that cannot be fixed by retrying stops and alerts. */
    suspend fun drainOutbox(): Int {
        val due = db.tx(Scope.SYSTEM) {
            query("""UPDATE agg_outbox SET next_at = now() + interval '60 seconds' WHERE id IN (
                       SELECT id FROM agg_outbox WHERE status = 'PENDING' AND next_at <= now() ORDER BY id LIMIT 20 FOR UPDATE SKIP LOCKED)
                     RETURNING id, outlet_id, order_id, action, payload, attempts""") {
                listOf(it.getLong("id"), it.uuid("outlet_id")!!, it.getObject("order_id") as Long?, it.getString("action"), it.getString("payload"), it.getInt("attempts"))
            }.sortedBy { it[0] as Long }
        }
        // restaurants side by side (one slow integrator must not hold up the others); in order within each restaurant
        kotlinx.coroutines.coroutineScope { due.groupBy { it[1] as UUID }.values.map { mine -> async { for (row in mine) {
            val id = row[0] as Long; val outlet = row[1] as UUID; val orderId = row[2] as Long?; val action = row[3] as String
            val payload = json.parseToJsonElement(row[4] as String).jsonObject; val attempts = (row[5] as Int) + 1
            val (ch, integratorId) = db.tx(Scope(outletId = outlet)) { channel(outlet)?.takeIf { it.enabled && addonOn(outlet) } to (orderId?.let { o -> one("SELECT integrator_id FROM agg_orders WHERE id = ?", o) { it.getString(1) } } ?: "") }
            val adapter = ch?.let { adapters[it.provider] }
            val (err, retry) = if (ch == null || adapter == null) "Zomato / Swiggy is not connected or switched off." to false else adapter.call(transport, ch, action, integratorId, payload)
            val failedFinal = db.tx(Scope(outletId = outlet)) {
                when {
                    err == null -> {
                        update("UPDATE agg_outbox SET status = 'DONE', attempts = ?, done_at = now(), last_error = '' WHERE id = ?", attempts, id)
                        orderId?.let { event(outlet, it, "CALL_OK", "", action) }
                        update("UPDATE outlet_channels SET status = 'OK', status_msg = '' WHERE outlet_id = ?", outlet); false
                    }
                    retry && attempts < 30 -> update("UPDATE agg_outbox SET attempts = ?, next_at = now() + (? || ' seconds')::interval, last_error = ? WHERE id = ?",
                        attempts, backoff[(attempts - 1).coerceAtMost(backoff.lastIndex)].toString(), err.take(300), id).let { false }
                    else -> {
                        update("UPDATE agg_outbox SET status = 'FAILED', attempts = ?, last_error = ? WHERE id = ?", attempts, err.take(300), id)
                        orderId?.let { event(outlet, it, "CALL_FAILED", "", "$action: ${err.take(200)}") }
                        update("UPDATE outlet_channels SET status = 'FAILED', status_msg = ? WHERE outlet_id = ?", err.take(300), outlet)
                        notify(outlet, "online"); true
                    }
                }
            }
            if (failedFinal) alerts(outlet, "CHANNEL_FAILED")
        } } }.awaitAll() }
        return due.size
    }

    /**
     * Unanswered orders: auto-accept when switched on, alert the owner once when nobody has answered in time (whether
     * or not a counter has it on screen), mark timeouts; and retry POS follow-ups that were refused earlier.
     */
    suspend fun watch() {
        val rows = db.tx(Scope.SYSTEM) {
            query("""SELECT o.id, o.outlet_id, o.device_got_at IS NOT NULL AS seen, o.alerted_at IS NOT NULL AS alerted, EXTRACT(EPOCH FROM now() - o.received_at) AS age,
                            o.accept_by < now() AS late, c.auto_accept, c.auto_accept_secs, c.escalate_secs, o.issue
                     FROM agg_orders o JOIN outlet_channels c ON c.outlet_id = o.outlet_id WHERE o.state = 'NEW' AND c.enabled ORDER BY o.id LIMIT 500""") {
                listOf(it.getLong(1), it.uuid("outlet_id")!!, it.getBoolean("seen"), it.getBoolean("alerted"), it.getDouble("age"), it.getBoolean("late"),
                    it.getBoolean("auto_accept"), it.getInt("auto_accept_secs"), it.getInt("escalate_secs"), it.getString("issue"))
            }
        }
        for (r in rows) {
            val id = r[0] as Long; val outlet = r[1] as UUID; val seen = r[2] as Boolean; val alerted = r[3] as Boolean; val age = r[4] as Double
            when {
                r[5] as Boolean -> db.tx(Scope(outletId = outlet)) {
                    if (update("UPDATE agg_orders SET state = 'TIMED_OUT', updated_at = now() WHERE id = ? AND state = 'NEW'", id) > 0) {
                        event(outlet, id, "TIMED_OUT"); notify(outlet, "online")
                    }
                }
                r[6] as Boolean && age >= (r[7] as Int) && !(r[9] as String).startsWith("Auto-accept failed") -> try {
                    act(null, outlet, id, AggActionReq("ACCEPT"))
                } catch (e: PosError) {
                    db.tx(Scope(outletId = outlet)) {
                        update("UPDATE agg_orders SET issue = ? WHERE id = ?", "Auto-accept failed: ${e.msg.en}".take(300), id)
                        event(outlet, id, "AUTO_ACCEPT_FAILED", "", e.msg.en); notify(outlet, "online")
                    }
                } catch (e: ApiError) { log.warn("auto-accept $id: ${e.message}") }
                !alerted && age >= (r[8] as Int) -> {
                    db.tx(Scope(outletId = outlet)) {
                        update("UPDATE agg_orders SET alerted_at = now() WHERE id = ?", id)
                        event(outlet, id, "OWNER_ALERTED", "", if (seen) "shown on a counter but not answered" else "no counter has it on screen")
                    }
                    alerts(outlet, "ORDER_WAITING")
                }
            }
        }
        // the platform moved on but the POS order did not (e.g. the day was not started): try again every round
        val stuck = db.tx(Scope.SYSTEM) {
            query("""SELECT a.id, a.outlet_id FROM agg_orders a JOIN orders o ON o.agg_order_id = a.id
                     WHERE o.status = 'OPEN' AND a.state IN ('READY', 'DISPATCHED', 'COMPLETED', 'CANCELLED', 'TIMED_OUT', 'REJECTED')
                       AND a.updated_at > now() - interval '2 days' ORDER BY a.id LIMIT 50""") { it.getLong(1) to it.uuid("outlet_id")!! }
        }
        stuck.forEach { (id, outlet) -> followUp(outlet, id) }
    }
}
