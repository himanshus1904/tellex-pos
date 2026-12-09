package com.tellex.cloud

import com.tellex.pos.cloudproto.AggActionReq
import com.tellex.pos.cloudproto.AggActionRes
import com.tellex.pos.cloudproto.AggFeed
import com.tellex.pos.cloudproto.AggItem
import com.tellex.pos.cloudproto.AggOption
import com.tellex.pos.cloudproto.AggOrderDto
import com.tellex.pos.cloudproto.ChannelReq
import com.tellex.pos.cloudproto.ChannelRes
import com.tellex.pos.cloudproto.ItemToggleReq
import com.tellex.pos.cloudproto.StoreToggleReq
import com.tellex.pos.integrations.HttpMethod
import com.tellex.pos.integrations.HttpRequest
import com.tellex.pos.integrations.HttpResponse
import com.tellex.pos.integrations.HttpTransport
import com.tellex.pos.integrations.HeaderKV
import com.tellex.pos.integrations.JdkHttpTransport
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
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

/** Encrypts integrator secrets at rest with TELLEX_SECRET_KEY (32 bytes, base64). Dev/test derive a key from the pepper. */
class SecretBoxServer(cfg: CloudConfig) {
    private val key: SecretKeySpec = run {
        val env = System.getenv("TELLEX_SECRET_KEY")
        val bytes = when {
            !env.isNullOrBlank() -> Base64.getDecoder().decode(env).also { require(it.size == 32) { "TELLEX_SECRET_KEY must be 32 bytes (base64)" } }
            cfg.dev -> java.security.MessageDigest.getInstance("SHA-256").digest(("secretbox:" + cfg.pepper).toByteArray())
            else -> error("TELLEX_SECRET_KEY is required in production")
        }
        SecretKeySpec(bytes, "AES")
    }
    private val rnd = java.security.SecureRandom()
    fun seal(s: String): String {
        if (s.isEmpty()) return ""
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }
        return Base64.getEncoder().encodeToString(iv + c.doFinal(s.toByteArray()))
    }
    fun open(s: String): String {
        if (s.isEmpty()) return ""
        val b = Base64.getDecoder().decode(s)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, b, 0, 12)) }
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
}

private fun JsonElement?.str(): String = (this as? JsonPrimitive)?.content.orEmpty()
private fun JsonObject.path(vararg p: String): JsonElement? { var e: JsonElement? = this; for (k in p) e = (e as? JsonObject)?.get(k); return e }
/** Rupees (number or string, possibly with decimals) to paise. */
private fun JsonElement?.paise(): Long = this.str().toDoubleOrNull()?.let { (it * 100).roundToLong() } ?: 0L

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

    override suspend fun call(t: HttpTransport, ch: Channel, action: String, integratorId: String, payload: JsonObject): Pair<String?, Boolean> {
        val auth = listOf(HeaderKV("Authorization", "apikey ${ch.username}:${ch.secret}"), HeaderKV("Content-Type", "application/json"))
        val (method, path, body) = when (action) {
            "ACCEPT" -> Triple(HttpMethod.POST, "/external/api/v1/orders/$integratorId/status/", buildJsonObject {
                put("new_status", "Acknowledged"); put("message", "Accepted"); put("extra", buildJsonObject { put("prep_time_mins", payload["prepMinutes"].str().toIntOrNull() ?: ch.prepMinutes) }) })
            "REJECT" -> Triple(HttpMethod.POST, "/external/api/v1/orders/$integratorId/status/", buildJsonObject { put("new_status", "Cancelled"); put("message", payload["reason"].str().ifEmpty { "Rejected by restaurant" }) })
            "READY" -> Triple(HttpMethod.POST, "/external/api/v1/orders/$integratorId/status/", buildJsonObject { put("new_status", "Food Ready"); put("message", "Food ready") })
            "STORE" -> Triple(HttpMethod.POST, "/hub/api/v1/location/", buildJsonObject { put("location_ref_id", ch.storeRef); put("action", if (payload["open"].str() == "true") "enable" else "disable") })
            "ITEMS" -> Triple(HttpMethod.POST, "/hub/api/v1/items/", buildJsonObject { put("location_ref_id", ch.storeRef); put("item_ref_ids", payload["refs"] ?: JsonArray(emptyList())); put("action", if (payload["available"].str() == "true") "enable" else "disable") })
            "MENU" -> Triple(HttpMethod.POST, "/external/api/v1/inventory/locations/${ch.storeRef}/", upCatalogue(payload))
            else -> return "Unknown action $action" to false
        }
        return send(t, method, ch.apiBase.trimEnd('/') + path, auth, body)
    }
}

/**
 * Tellex generic format: the integrator (or a test harness) posts an [AggOrderDto]-shaped JSON; we call back
 * POST {apiBase}/orders/{integratorId}/status with {"status", "reason", "prepMinutes"} and a Bearer secret.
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

    override suspend fun call(t: HttpTransport, ch: Channel, action: String, integratorId: String, payload: JsonObject): Pair<String?, Boolean> {
        val path = when (action) { "STORE" -> "/store"; "ITEMS" -> "/items"; else -> "/orders/$integratorId/status" }
        val body = buildJsonObject { put("status", action); payload.forEach { (k, v) -> put(k, v) } }
        return send(t, HttpMethod.POST, ch.apiBase.trimEnd('/') + path, listOf(HeaderKV("Authorization", "Bearer ${ch.secret}"), HeaderKV("Content-Type", "application/json")), body)
    }
}

/** Our catalogue (see [Online.catalogue]) in UrbanPiper's inventory shape. To be verified against their sandbox. */
private fun upCatalogue(c: JsonObject): JsonObject = buildJsonObject {
    put("flush_items", false)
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
            put("opt_grp_ref_ids", JsonArray(listOf(o["group"] ?: JsonPrimitive("")))); put("available", true) } }))
}

private suspend fun send(t: HttpTransport, m: HttpMethod, url: String, h: List<HeaderKV>, body: JsonObject): Pair<String?, Boolean> = try {
    val r: HttpResponse = t.execute(HttpRequest(m, url, h, body.toString().toByteArray(), "application/json"))
    when {
        r.code in 200..299 -> null to false
        r.code == 408 || r.code == 429 || r.code >= 500 -> "Integrator busy (HTTP ${r.code})" to true
        else -> "Integrator refused (HTTP ${r.code}): ${r.body.take(160)}" to false
    }
} catch (e: java.io.IOException) { "Network: ${e.message?.take(100)}" to true }

/** [alerts] is told (outlet, kind) for owner alerts: ORDER_WAITING, CHANNEL_FAILED. */
class Online(private val db: Db, private val cfg: CloudConfig, private val outlets: Outlets, private val alerts: suspend (UUID, String) -> Unit = { _, _ -> }) {
    private val log = LoggerFactory.getLogger("online")
    private val box = SecretBoxServer(cfg)
    var transport: HttpTransport = JdkHttpTransport()
    private val adapters = mapOf("URBANPIPER" to UrbanPiperAdapter(), "GENERIC" to GenericAdapter())

    /** Wakes long-polling devices of an outlet when something about its orders changes (this server only; others time out). */
    private val signals = java.util.concurrent.ConcurrentHashMap<UUID, kotlinx.coroutines.flow.MutableStateFlow<Long>>()
    private fun signal(outlet: UUID) { signals.computeIfAbsent(outlet) { kotlinx.coroutines.flow.MutableStateFlow(0L) }.update { it + 1 } }

    /** Like [feed], but waits up to [waitSecs] for news when there is none yet (instant delivery without an always-open socket). */
    suspend fun longPoll(d: DeviceCtx, cursor: String, waitSecs: Int): AggFeed {
        val flow = signals.computeIfAbsent(d.outletId) { kotlinx.coroutines.flow.MutableStateFlow(0L) }
        val seen = flow.value
        val first = feed(d, cursor)
        if (first.orders.isNotEmpty() || waitSecs <= 0) return first
        kotlinx.coroutines.withTimeoutOrNull(waitSecs.coerceAtMost(30) * 1000L) { flow.first { it != seen } }
        return feed(d, cursor)
    }

    companion object {
        val STATES = setOf("NEW", "ACCEPTED", "REJECTED", "READY", "DISPATCHED", "COMPLETED", "CANCELLED", "TIMED_OUT")
        private val FINAL = setOf("REJECTED", "COMPLETED", "CANCELLED", "TIMED_OUT")
        /** Which device / portal actions are allowed from which state. */
        val NEXT = mapOf("ACCEPT" to setOf("NEW"), "REJECT" to setOf("NEW"), "READY" to setOf("ACCEPTED"))
        val TARGET = mapOf("ACCEPT" to "ACCEPTED", "REJECT" to "REJECTED", "READY" to "READY")
        private val backoff = longArrayOf(5, 15, 30, 60, 120, 300, 600)
    }

    private fun Tx.channel(outlet: UUID): Channel? = one("SELECT * FROM outlet_channels WHERE outlet_id = ?", outlet) {
        Channel(outlet, it.getString("provider"), it.getString("api_base"), it.getString("username"), box.open(it.getString("secret_enc")), it.getString("store_ref"),
            it.getBoolean("auto_accept"), it.getInt("auto_accept_secs"), it.getInt("escalate_secs"), it.getInt("prep_minutes"), it.getBoolean("enabled"))
    }

    // ---------------------------------------------------------------- set-up (owner)

    suspend fun channel(me: Me, outlet: UUID): ChannelRes? = db.tx(me.scope) {
        with(outlets) { role(me, outlet) }
        one("SELECT * FROM outlet_channels WHERE outlet_id = ?", outlet) { r ->
            ChannelRes(r.getString("provider"), r.getString("api_base"), r.getString("username"), r.getString("secret_enc").isNotEmpty(), r.getString("store_ref"),
                r.getBoolean("auto_accept"), r.getInt("auto_accept_secs"), r.getInt("escalate_secs"), r.getInt("prep_minutes"), r.getBoolean("enabled"),
                r.getString("status"), r.getString("status_msg"), hookUrl(r.getString("provider"), outlet))
        }
    }

    private fun hookUrl(provider: String, outlet: UUID) = "${cfg.publicUrl}/v1/hooks/${provider.lowercase()}/$outlet"

    suspend fun saveChannel(me: Me, outlet: UUID, r: ChannelReq, ip: String): ChannelRes {
        if (r.provider !in adapters.keys) throw bad("Choose the integrator.")
        val base = r.apiBase.trim().trimEnd('/')
        if (base.isNotEmpty() && !base.startsWith("https://") && !cfg.dev) throw bad("The integrator address must start with https://")
        if (r.autoAcceptSecs !in 15..600 || r.escalateSecs !in 10..600 || r.prepMinutes !in 5..120) throw bad("Check the times: auto-accept 15–600 s, alert 10–600 s, preparation 5–120 min.")
        val token = Secrets.token(24)
        return db.tx(me.scope) {
            if (with(outlets) { role(me, outlet) } != "OWNER") throw denied("Only the owner can connect Zomato / Swiggy.")
            val exists = long("SELECT COUNT(*) FROM outlet_channels WHERE outlet_id = ?", outlet) > 0
            val newToken = !exists || r.rotateWebhookToken
            update("""INSERT INTO outlet_channels(outlet_id, provider, api_base, username, secret_enc, store_ref, hook_token_hash, auto_accept, auto_accept_secs, escalate_secs, prep_minutes, enabled)
                      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                      ON CONFLICT (outlet_id) DO UPDATE SET provider = EXCLUDED.provider, api_base = EXCLUDED.api_base, username = EXCLUDED.username,
                        secret_enc = CASE WHEN ? THEN EXCLUDED.secret_enc ELSE outlet_channels.secret_enc END, store_ref = EXCLUDED.store_ref,
                        hook_token_hash = CASE WHEN ? THEN EXCLUDED.hook_token_hash ELSE outlet_channels.hook_token_hash END,
                        auto_accept = EXCLUDED.auto_accept, auto_accept_secs = EXCLUDED.auto_accept_secs, escalate_secs = EXCLUDED.escalate_secs,
                        prep_minutes = EXCLUDED.prep_minutes, enabled = EXCLUDED.enabled, updated_at = now()""",
                outlet, r.provider, base, r.username.trim().take(80), box.seal(r.secret?.trim().orEmpty()), r.storeRef.trim().take(80), Secrets.sha256("hook:" + token),
                r.autoAccept, r.autoAcceptSecs, r.escalateSecs, r.prepMinutes, r.enabled, !r.secret.isNullOrBlank(), newToken)
            audit(me.id, outlet, "CHANNEL_SAVE", "${r.provider} store=${r.storeRef.take(40)} autoAccept=${r.autoAccept}/${r.autoAcceptSecs}s secret=${!r.secret.isNullOrBlank()} newToken=$newToken", ip)
            ChannelRes(r.provider, base, r.username, true, r.storeRef, r.autoAccept, r.autoAcceptSecs, r.escalateSecs, r.prepMinutes, r.enabled, "NOT_CHECKED", "",
                hookUrl(r.provider, outlet), if (newToken) token else null)
        }
    }

    // ---------------------------------------------------------------- webhook

    /**
     * Saves the order before answering (the integrator retries until we answer 2xx, and duplicates are ignored),
     * so an order acknowledged by us can never be lost. Kept fast: no calls out from here.
     */
    suspend fun webhook(provider: String, outlet: UUID, token: String, body: String): Int {
        val adapter = adapters[provider.uppercase()] ?: throw notFound()
        val ok = db.tx(Scope.SYSTEM) { one("SELECT hook_token_hash FROM outlet_channels WHERE outlet_id = ? AND enabled", outlet) { it.getString(1) } }
        if (ok == null || token.length < 20 || !Secrets.same(ok, Secrets.sha256("hook:$token"))) throw unauth("Bad webhook token.")
        val raw = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: throw bad("Not JSON.")
        return when (val m = adapter.parse(raw)) {
            is Inbound.NewOrder -> db.tx(Scope(outletId = outlet)) {
                val o = m.order
                if (o.externalId.isBlank() || o.items.isEmpty()) throw bad("Order without id or items.")
                val acceptBy = o.acceptBy?.let { Instant.ofEpochMilli(it) } ?: Instant.now().plusSeconds(5 * 60)
                val id = one("""INSERT INTO agg_orders(outlet_id, platform, external_id, integrator_id, state, order_json, raw, accept_by)
                                VALUES (?, ?, ?, ?, 'NEW', ?, ?, ?) ON CONFLICT (outlet_id, platform, external_id) DO NOTHING RETURNING id""",
                    outlet, o.platform, o.externalId.take(80), m.integratorId.take(80), Tx.Json(json.encodeToString(AggOrderDto.serializer(), o)), Tx.Json(raw.toString()), acceptBy) { it.getLong(1) }
                if (id != null) update("INSERT INTO agg_events(order_id, kind, details) VALUES (?, 'RECEIVED', ?)", id, "${o.platform} ${o.externalId.take(40)} total=${o.total}")
                200
            }.also { signal(outlet) }
            is Inbound.Update -> db.tx(Scope(outletId = outlet)) {
                val row = one("SELECT id, state FROM agg_orders WHERE outlet_id = ? AND (integrator_id = ? OR (platform = ? AND external_id = ?)) LIMIT 1 FOR UPDATE",
                    outlet, m.integratorId, m.platform, m.externalId) { it.getLong(1) to it.getString(2) } ?: return@tx 200
                val newState = m.state?.takeIf { it in STATES && row.second !in FINAL }
                update("""UPDATE agg_orders SET state = COALESCE(?, state),
                            order_json = order_json || jsonb_build_object('riderName', ?::text, 'riderPhone', ?::text, 'riderStatus', ?::text, 'cancelReason', ?::text),
                            updated_at = now() WHERE id = ?""", newState, m.riderName.take(60), m.riderPhone.take(20), m.riderStatus.take(30), m.reason.take(200), row.first)
                update("INSERT INTO agg_events(order_id, kind, details) VALUES (?, ?, ?)", row.first, "UPDATE_" + (newState ?: "INFO"), "${m.riderStatus} ${m.reason}".trim().take(300))
                200
            }.also { signal(outlet) }
            Inbound.Ignore -> 200
        }
    }

    // ---------------------------------------------------------------- device feed and actions

    private fun dto(r: java.sql.ResultSet): AggOrderDto {
        val o = json.decodeFromString(AggOrderDto.serializer(), r.getString("order_json"))
        return AggOrderDto(r.getLong("id"), o.platform, o.externalId, r.getString("state"), o.customerName, o.customerPhone, o.address, o.note, o.items, o.subtotal, o.discount,
            o.platformDiscount, o.packaging, o.delivery, o.taxes, o.total, o.paymentMode, r.getTimestamp("received_at").time, r.getTimestamp("accept_by")?.time,
            o.prepMinutes, r.getString("acted_by"), o.riderName, o.riderPhone, o.riderStatus, o.cancelReason, r.getTimestamp("updated_at").time)
    }

    /** Orders changed after [cursor] ("<updatedAtMicros>:<id>"), oldest first. The device acknowledges what it saved. */
    suspend fun feed(d: DeviceCtx, cursor: String): AggFeed = db.tx(d.scope) {
        if (!d.current) return@tx AggFeed(emptyList(), cursor)
        val (us, id) = cursor.split(':').let { (it.getOrNull(0)?.toLongOrNull() ?: 0L) to (it.getOrNull(1)?.toLongOrNull() ?: 0L) }
        val rows = query("""SELECT *, (EXTRACT(EPOCH FROM updated_at) * 1000000)::bigint AS us FROM agg_orders WHERE outlet_id = ?
                            AND ((EXTRACT(EPOCH FROM updated_at) * 1000000)::bigint, id) > (?, ?) ORDER BY updated_at, id LIMIT 100""", d.outletId, us, id) { dto(it) to "${it.getLong("us")}:${it.getLong("id")}" }
        AggFeed(rows.map { it.first }, rows.lastOrNull()?.second ?: cursor)
    }

    suspend fun ack(d: DeviceCtx, ids: List<Long>) = db.tx(d.scope) {
        ids.take(200).forEach { id ->
            if (update("UPDATE agg_orders SET device_got_at = now() WHERE id = ? AND outlet_id = ? AND device_got_at IS NULL", id, d.outletId) > 0)
                update("INSERT INTO agg_events(order_id, kind) VALUES (?, 'DEVICE_GOT')", id)
        }
    }

    /**
     * Accept / reject / ready, from the main device (any screen) or the owner portal. Repeats are harmless: an order
     * already in the wanted state returns that state; a different final state is reported ("already accepted by …").
     */
    suspend fun act(scope: Scope, outlet: UUID, orderId: Long, r: AggActionReq, actor: String): AggActionRes {
        val target = TARGET[r.action] ?: throw bad("Unknown action.")
        if (r.action == "REJECT" && r.reason.isBlank()) throw bad("Choose a reason to reject.")
        return db.tx(scope) {
            val (state, actedBy) = one("SELECT state, acted_by FROM agg_orders WHERE id = ? AND outlet_id = ? FOR UPDATE", orderId, outlet) { it.getString(1) to it.getString(2) } ?: throw notFound("Order not found.")
            if (state == target) return@tx AggActionRes(state)
            if (state !in NEXT.getValue(r.action))
                throw ApiError(HttpStatusCode.Conflict, "STATE", when (state) {
                    "ACCEPTED" -> "Already accepted by $actedBy."; "REJECTED" -> "Already rejected by $actedBy."; "TIMED_OUT" -> "The platform timed this order out."
                    "CANCELLED" -> "The customer or platform cancelled this order."; else -> "This order is $state."
                })
            val ch = channel(outlet) ?: throw bad("Zomato / Swiggy is not connected for this outlet.")
            val prep = if (r.prepMinutes in 5..120) r.prepMinutes else ch.prepMinutes
            update("UPDATE agg_orders SET state = ?, acted_by = ?, acted_at = now(), order_json = order_json || jsonb_build_object('prepMinutes', ?::int), updated_at = now() WHERE id = ?",
                target, actor.take(60), prep, orderId)
            update("INSERT INTO agg_events(order_id, kind, actor, details) VALUES (?, ?, ?, ?)", orderId, r.action, actor.take(60), (if (r.action == "REJECT") r.reason else "prep=$prep").take(200))
            update("INSERT INTO agg_outbox(outlet_id, order_id, action, payload) VALUES (?, ?, ?, ?)", outlet, orderId, r.action,
                Tx.Json(buildJsonObject { put("prepMinutes", prep); put("reason", r.reason.take(200)) }.toString()))
            AggActionRes(target)
        }.also { signal(outlet) }
    }

    suspend fun toggleStore(scope: Scope, outlet: UUID, r: StoreToggleReq, actor: String) = db.tx(scope) {
        channel(outlet) ?: throw bad("Zomato / Swiggy is not connected for this outlet.")
        update("INSERT INTO agg_outbox(outlet_id, action, payload) VALUES (?, 'STORE', ?)", outlet, Tx.Json(buildJsonObject { put("open", r.open); put("platform", r.platform) }.toString()))
        audit(null, outlet, "STORE_TOGGLE", "${r.platform} open=${r.open} by ${actor.take(40)}", "")
    }

    suspend fun toggleItems(scope: Scope, outlet: UUID, r: ItemToggleReq, actor: String) = db.tx(scope) {
        if (r.refs.isEmpty() || r.refs.size > 500) throw bad("Choose the items.")
        channel(outlet) ?: throw bad("Zomato / Swiggy is not connected for this outlet.")
        update("INSERT INTO agg_outbox(outlet_id, action, payload) VALUES (?, 'ITEMS', ?)", outlet,
            Tx.Json(buildJsonObject { put("available", r.available); put("refs", JsonArray(r.refs.map { JsonPrimitive(it.take(80)) })) }.toString()))
        audit(null, outlet, "ITEM_TOGGLE", "${r.refs.size} items available=${r.available} by ${actor.take(40)}", "")
    }

    /**
     * The outlet's menu, built from the rows its device uploaded: item codes are the references the platform sends back
     * with each order (so orders map to our items). Sizes become a required "Size" option group with the size prices.
     */
    fun Tx.catalogue(outlet: UUID, platform: String): JsonObject {
        fun rows(t: String) = query("SELECT data FROM sync_rows WHERE outlet_id = ? AND tbl = ? AND NOT deleted", outlet, t) { json.parseToJsonElement(it.getString(1)).jsonObject }
        val cats = rows("categories").filter { it["active"].str() != "0" }
        val items = rows("menu_items").filter { it["active"].str() != "0" }
        val variants = rows("item_variants").filter { it["active"].str() != "0" }
        val groups = rows("addon_groups").filter { it["active"].str() != "0" }
        val addons = rows("addons").filter { it["active"].str() != "0" }
        val links = rows("item_addon_groups")
        val priceKey = if (platform == "SWIGGY") "priceSwiggy" else "priceZomato"
        fun price(o: JsonObject) = (o[priceKey].str().toLongOrNull() ?: o["priceDelivery"].str().toLongOrNull() ?: o["priceDineIn"].str().toLongOrNull() ?: 0)
        val code = items.associate { it["id"].str() to it["code"].str() }
        return buildJsonObject {
            put("categories", JsonArray(cats.map { c -> buildJsonObject { put("ref", "C" + c["id"].str()); put("name", c["name"].str()); put("sort", c["sortOrder"].str().toIntOrNull() ?: 0) } }))
            put("items", JsonArray(items.map { i -> buildJsonObject { put("ref", i["code"].str()); put("name", i["name"].str()); put("category", "C" + i["categoryId"].str())
                put("price", price(i)); put("veg", i["isVeg"].str() == "1"); put("available", true) } }))
            val sizeGroups = variants.groupBy { it["menuItemId"].str() }
            put("groups", JsonArray(sizeGroups.map { (itemId, _) -> buildJsonObject { put("ref", "S$itemId"); put("name", "Size"); put("min", 1); put("max", 1); put("items", JsonArray(listOfNotNull(code[itemId]).map { JsonPrimitive(it) })) } } +
                groups.map { g -> buildJsonObject { put("ref", "G" + g["id"].str()); put("name", g["name"].str()); put("min", g["minSelect"].str().toIntOrNull() ?: 0); put("max", g["maxSelect"].str().toIntOrNull() ?: 1)
                    put("items", JsonArray(links.filter { it["groupId"].str() == g["id"].str() }.mapNotNull { code[it["menuItemId"].str()] }.map { JsonPrimitive(it) })) } }))
            put("options", JsonArray(variants.map { v -> buildJsonObject { put("ref", "V" + v["id"].str()); put("name", v["name"].str()); put("group", "S" + v["menuItemId"].str()); put("price", price(v)) } } +
                addons.map { a -> buildJsonObject { put("ref", "A" + a["id"].str()); put("name", a["name"].str()); put("group", "G" + a["groupId"].str()); put("price", a["price"].str().toLongOrNull() ?: 0) } }))
        }
    }

    /** Queues the outlet's current menu for the integrator (one call per platform price list). */
    suspend fun pushMenu(scope: Scope, outlet: UUID, actor: String): Int = db.tx(scope) {
        channel(outlet) ?: throw bad("Zomato / Swiggy is not connected for this outlet.")
        val c = catalogue(outlet, "ZOMATO")
        if ((c["items"] as JsonArray).isEmpty()) throw bad("The cloud has no menu for this outlet yet. Wait for the upload to finish.")
        update("INSERT INTO agg_outbox(outlet_id, action, payload) VALUES (?, 'MENU', ?)", outlet, Tx.Json(c.toString()))
        audit(null, outlet, "MENU_PUSH", "${(c["items"] as JsonArray).size} items by ${actor.take(40)}", "")
        (c["items"] as JsonArray).size
    }

    suspend fun portalOrders(me: Me, outlet: UUID): List<AggOrderDto> = db.tx(me.scope) {
        with(outlets) { role(me, outlet) }
        query("SELECT * FROM agg_orders WHERE outlet_id = ? AND received_at > now() - interval '2 days' ORDER BY received_at DESC LIMIT 200", outlet) { dto(it) }
    }

    // ---------------------------------------------------------------- background work

    fun start(scope: CoroutineScope) {
        scope.launch { while (true) { runCatching { drainOutbox() }.onFailure { log.error("outbox", it) }; delay(2_000) } }
        scope.launch { while (true) { runCatching { watch() }.onFailure { log.error("watch", it) }; delay(5_000) } }
    }

    /** Sends queued integrator calls; retried with growing gaps; order calls stop mattering once the order is final elsewhere. */
    suspend fun drainOutbox(): Int {
        val due = db.tx(Scope.SYSTEM) {
            query("""UPDATE agg_outbox SET next_at = now() + interval '60 seconds' WHERE id IN (
                       SELECT id FROM agg_outbox WHERE status = 'PENDING' AND next_at <= now() ORDER BY id LIMIT 20 FOR UPDATE SKIP LOCKED)
                     RETURNING id, outlet_id, order_id, action, payload, attempts""") {
                listOf(it.getLong("id"), it.uuid("outlet_id")!!, it.getObject("order_id") as Long?, it.getString("action"), it.getString("payload"), it.getInt("attempts"))
            }
        }
        for (row in due) {
            val id = row[0] as Long; val outlet = row[1] as UUID; val orderId = row[2] as Long?; val action = row[3] as String
            val payload = json.parseToJsonElement(row[4] as String).jsonObject; val attempts = (row[5] as Int) + 1
            val (ch, integratorId) = db.tx(Scope(outletId = outlet)) { channel(outlet) to (orderId?.let { o -> one("SELECT integrator_id FROM agg_orders WHERE id = ?", o) { it.getString(1) } } ?: "") }
            val adapter = ch?.let { adapters[it.provider] }
            val (err, retry) = if (ch == null || adapter == null) "Not connected" to false else adapter.call(transport, ch, action, integratorId, payload)
            val failedFinal = db.tx(Scope.SYSTEM) {
                when {
                    err == null -> {
                        update("UPDATE agg_outbox SET status = 'DONE', attempts = ?, done_at = now(), last_error = '' WHERE id = ?", attempts, id)
                        orderId?.let { update("INSERT INTO agg_events(order_id, kind, details) VALUES (?, 'CALL_OK', ?)", it, action) }
                        update("UPDATE outlet_channels SET status = 'OK', status_msg = '' WHERE outlet_id = ?", outlet); false
                    }
                    retry && attempts < 30 -> update("UPDATE agg_outbox SET attempts = ?, next_at = now() + (? || ' seconds')::interval, last_error = ? WHERE id = ?",
                        attempts, backoff[(attempts - 1).coerceAtMost(backoff.lastIndex)].toString(), err.take(300), id).let { false }
                    else -> {
                        update("UPDATE agg_outbox SET status = 'FAILED', attempts = ?, last_error = ? WHERE id = ?", attempts, err.take(300), id)
                        orderId?.let { update("INSERT INTO agg_events(order_id, kind, details) VALUES (?, 'CALL_FAILED', ?)", it, "$action: ${err.take(200)}") }
                        update("UPDATE outlet_channels SET status = 'FAILED', status_msg = ? WHERE outlet_id = ?", err.take(300), outlet); true
                    }
                }
            }
            if (failedFinal) alerts(outlet, "CHANNEL_FAILED")
        }
        return due.size
    }

    /** Unanswered orders: tell the owner when the tablet has not received one, auto-accept if switched on, mark timeouts. */
    suspend fun watch() {
        val rows = db.tx(Scope.SYSTEM) {
            query("""SELECT o.id, o.outlet_id, o.device_got_at IS NOT NULL AS got, o.alerted_at IS NOT NULL AS alerted, EXTRACT(EPOCH FROM now() - o.received_at) AS age,
                            o.accept_by < now() AS late, c.auto_accept, c.auto_accept_secs, c.escalate_secs
                     FROM agg_orders o JOIN outlet_channels c ON c.outlet_id = o.outlet_id WHERE o.state = 'NEW'""") {
                listOf(it.getLong(1), it.uuid("outlet_id")!!, it.getBoolean("got"), it.getBoolean("alerted"), it.getDouble("age"), it.getBoolean("late"), it.getBoolean("auto_accept"), it.getInt("auto_accept_secs"), it.getInt("escalate_secs"))
            }
        }
        for (r in rows) {
            val id = r[0] as Long; val outlet = r[1] as UUID; val got = r[2] as Boolean; val alerted = r[3] as Boolean; val age = r[4] as Double
            when {
                r[5] as Boolean -> db.tx(Scope.SYSTEM) {
                    if (update("UPDATE agg_orders SET state = 'TIMED_OUT', updated_at = now() WHERE id = ? AND state = 'NEW'", id) > 0) update("INSERT INTO agg_events(order_id, kind) VALUES (?, 'TIMED_OUT')", id)
                }.also { signal(outlet) }
                r[6] as Boolean && age >= (r[7] as Int) -> runCatching { act(Scope.SYSTEM, outlet, id, AggActionReq("ACCEPT"), "Auto-accept") }
                !got && !alerted && age >= (r[8] as Int) -> {
                    db.tx(Scope.SYSTEM) { update("UPDATE agg_orders SET alerted_at = now() WHERE id = ?", id); update("INSERT INTO agg_events(order_id, kind) VALUES (?, 'OWNER_ALERTED')", id) }
                    alerts(outlet, "ORDER_WAITING")
                }
            }
        }
    }
}
