package com.tellex.pos.integrations

import com.tellex.pos.core.L
import java.time.Instant
import java.time.ZoneId

/** Channels in the order most restaurants prefer to try them. The order per message is configurable. */
enum class MsgChannel(val label: String) { WHATSAPP("WhatsApp"), RCS("RCS"), SMS("SMS") }

/**
 * Messages the POS can send. [vars] are the {names} a template may use; [ttlMinutes] is how long a message
 * stays worth sending (a "food ready" note an hour late is worse than none).
 */
enum class MsgEvent(val label: L, val vars: List<String>, val defaultText: String, val ttlMinutes: Int, val toOwner: Boolean = false) {
    BILL_PAID(
        L("Bill after payment", "भुगतान के बाद बिल"),
        // {link}: the bill's page (WhatsApp / RCS). SMS templates (DLT: 30 characters per variable) keep the address as fixed
        // text and use only {link_id}, e.g. "https://<your domain>/b/{link_id}".
        listOf("customer", "restaurant", "bill", "amount", "amount_inr", "date", "time", "link", "link_id"),
        "Dear {customer}, thank you for visiting {restaurant}. Bill {bill} for Rs {amount} is paid.", 12 * 60,
    ),
    ORDER_READY(
        L("Order ready (takeaway)", "ऑर्डर तैयार (टेकअवे)"),
        listOf("customer", "restaurant", "order"),
        "Dear {customer}, your order {order} at {restaurant} is ready for pickup.", 30,
    ),
    OUT_FOR_DELIVERY(
        L("Out for delivery", "डिलीवरी के लिए निकला"),
        listOf("customer", "restaurant", "order", "rider", "rider_phone"),
        "Dear {customer}, your order {order} from {restaurant} is on the way with {rider} ({rider_phone}).", 60,
    ),
    CREDIT_BILL(
        L("Credit (udhaar) bill", "उधार बिल"),
        listOf("customer", "restaurant", "bill", "amount", "due"),
        "Dear {customer}, Rs {amount} for bill {bill} at {restaurant} is added to your account. Total due Rs {due}.", 24 * 60,
    ),
    DUES_RECEIVED(
        L("Dues payment received", "बकाया भुगतान मिला"),
        listOf("customer", "restaurant", "amount", "due", "receipt"),
        "Dear {customer}, {restaurant} received Rs {amount} (receipt {receipt}). Balance due Rs {due}.", 24 * 60,
    ),
    WALLET_TOPUP(
        L("Wallet top-up", "वॉलेट टॉप-अप"),
        listOf("customer", "restaurant", "amount", "balance"),
        "Dear {customer}, Rs {amount} is added to your {restaurant} wallet. Balance Rs {balance}.", 24 * 60,
    ),
    FEEDBACK(
        L("Feedback request", "फ़ीडबैक अनुरोध"),
        listOf("customer", "restaurant", "bill"),
        "Dear {customer}, thank you for choosing {restaurant}. Please reply with your feedback on bill {bill}.", 6 * 60,
    ),
    DAY_CLOSED(
        L("Day-end summary to owner", "मालिक को दिन-बंद सारांश"),
        listOf("restaurant", "date", "sales", "bills", "cash"),
        "{restaurant} day closed {date}. Sales Rs {sales}, {bills} bills, cash Rs {cash}.", 24 * 60, toOwner = true,
    );

    companion object { fun of(name: String): MsgEvent? = entries.firstOrNull { it.name == name } }
}

object MessageText {
    private val TOKEN = Regex("\\{([a-zA-Z0-9_]+)}")

    /** DLT allows at most 30 characters in each {#var#} of a registered SMS template. */
    const val SMS_VAR_MAX = 30
    const val MAX_LEN = 1000

    fun clean(v: String): String = v.replace(Regex("[\\p{Cntrl}]+"), " ").replace(Regex("\\s+"), " ").trim()

    /** Unknown {names} in a template, so typos are caught when it is saved and not when a customer is waiting. */
    fun unknownVars(event: MsgEvent, text: String): Set<String> = TOKEN.findAll(text).map { it.groupValues[1] }.toSet() - event.vars.toSet()

    fun render(text: String, vars: Map<String, String>, channel: MsgChannel): String {
        val out = TOKEN.replace(text) { m ->
            val v = clean(vars[m.groupValues[1]] ?: return@replace m.value)
            if (channel == MsgChannel.SMS) v.take(SMS_VAR_MAX) else v.take(200)
        }
        return out.take(MAX_LEN)
    }

    /** Ordered parameter values for WhatsApp / RCS template APIs ({var1}..{var10}). */
    fun params(names: List<String>, vars: Map<String, String>): List<String> =
        names.take(Placeholders.MAX_PARAMS).map { clean(vars[it].orEmpty()).take(200).ifEmpty { "-" } }

    fun parseParams(csv: String): List<String> = csv.split(',').map { it.trim() }.filter { it.isNotEmpty() }
}

/** What the sender should do next with one queued message. */
sealed interface Decision {
    data class Send(val channel: MsgChannel) : Decision
    data class Wait(val until: Long, val reason: String) : Decision
    data class Expire(val reason: String) : Decision
    /** Nothing can ever send it (not set up, customer not opted in). */
    data class Skip(val reason: String) : Decision
    /** Every possible channel rejected it. */
    data class Fail(val reason: String) : Decision
}

data class ChannelState(
    val channel: MsgChannel,
    /** Switched on, with a readable key. */
    val ready: Boolean,
    /** Not currently marked failed (or a fresh probe is allowed). */
    val healthy: Boolean,
    /** Message text (or template id) set for this event on this channel. */
    val hasTemplate: Boolean,
    val requiresOptIn: Boolean,
    /** Saved but the connection check has not passed yet: messages wait, they are neither sent nor dropped. */
    val unchecked: Boolean = false,
)

object OutboxPolicy {
    const val WAIT_MS = 5 * 60_000L
    const val PROBE_EVERY_MS = 30 * 60_000L
    const val FAILS_BEFORE_UNHEALTHY = 3
    private val backoffMs = longArrayOf(30_000, 60_000, 120_000, 300_000, 600_000, 900_000, 1_800_000)

    fun backoff(attempts: Int): Long = backoffMs[(attempts - 1).coerceIn(0, backoffMs.lastIndex)]

    /** RCS business messages may only start between 7 AM and 10 PM in India. */
    fun rcsAllowed(hour: Int) = hour in 7..21

    fun decide(
        now: Long, expiresAt: Long, consent: Boolean, tried: Set<MsgChannel>, order: List<MsgChannel>,
        states: Map<MsgChannel, ChannelState>, localHour: Int, lastError: String,
    ): Decision {
        if (now >= expiresAt) return Decision.Expire(if (lastError.isBlank()) "Not sent in time" else "Not sent in time: $lastError")
        var waitReason: String? = null
        var skipReason: String? = null
        for (c in order) {
            if (c in tried) continue
            val s = states[c]
            when {
                s == null || !s.ready -> skipReason = skipReason ?: "${c.label} is not set up"
                !s.hasTemplate -> skipReason = skipReason ?: "No ${c.label} message text for this event"
                s.requiresOptIn && !consent -> skipReason = skipReason ?: "Customer has not agreed to ${c.label} messages"
                c == MsgChannel.RCS && !rcsAllowed(localHour) -> waitReason = waitReason ?: "RCS is allowed only 7 AM–10 PM"
                s.unchecked -> waitReason = waitReason ?: "${c.label} connection not checked yet (More → Messages)"
                !s.healthy -> waitReason = waitReason ?: "${c.label} connection is not working"
                else -> return Decision.Send(c)
            }
        }
        return when {
            waitReason != null -> Decision.Wait(minOf(now + WAIT_MS, expiresAt), waitReason)
            tried.isNotEmpty() -> Decision.Fail(lastError.ifBlank { "Rejected by every channel" })
            else -> Decision.Skip(skipReason ?: "No channel is switched on for this message")
        }
    }

    /** Feedback requests never arrive at night: anything due 9 PM–9 AM moves to 9 AM. */
    fun politeTime(dueAt: Long, zone: ZoneId): Long {
        val t = Instant.ofEpochMilli(dueAt).atZone(zone)
        return when {
            t.hour >= 21 -> t.toLocalDate().plusDays(1).atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
            t.hour < 9 -> t.toLocalDate().atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
            else -> dueAt
        }
    }

    fun parseChannels(csv: String): List<MsgChannel> =
        csv.split(',').mapNotNull { n -> MsgChannel.entries.firstOrNull { it.name == n.trim() } }.distinct()
}
