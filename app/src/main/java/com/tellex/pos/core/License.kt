package com.tellex.pos.core

import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64

/*
 * Offline activation keys.
 *
 * Key text  = "TLX1-" + Crockford Base32( payload(19) || ECDSA-P256 signature r||s (64) ), dash every 5 symbols.
 * Payload   = ver(1) kid(1) plan(1) deviceHash(8) issuedDay(u16) expiryDay(u16, 0xFFFF = lifetime) serial(u32)
 *             days are calendar days counted from 2024-01-01.
 * The same format is produced by tools/license-manager.html (TLX-CORE block). Keep both in sync.
 */

object Crockford {
    const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    fun encode(bytes: ByteArray): String {
        val sb = StringBuilder((bytes.size * 8 + 4) / 5)
        var acc = 0; var bits = 0
        for (b in bytes) {
            acc = (acc shl 8) or (b.toInt() and 0xFF); bits += 8
            while (bits >= 5) { bits -= 5; sb.append(ALPHABET[(acc shr bits) and 31]) }
            acc = acc and ((1 shl bits) - 1)
        }
        if (bits > 0) sb.append(ALPHABET[(acc shl (5 - bits)) and 31])
        return sb.toString()
    }

    /** Decodes canonical symbols into exactly [n] bytes; null if the length or padding is wrong. */
    fun decode(symbols: CharSequence, n: Int): ByteArray? {
        val out = ByteArray(n); var acc = 0; var bits = 0; var i = 0
        for (c in symbols) {
            val v = ALPHABET.indexOf(c); if (v < 0) return null
            acc = (acc shl 5) or v; bits += 5
            if (bits >= 8) { bits -= 8; if (i >= n) return null; out[i++] = ((acc shr bits) and 0xFF).toByte() }
            acc = acc and ((1 shl bits) - 1)
        }
        return if (i == n && acc == 0) out else null
    }

    /** Uppercases and maps look-alikes (O→0, I/L→1). Null for anything that is not a symbol. */
    fun normalize(c: Char): Char? {
        val u = c.uppercaseChar()
        val m = when (u) { 'O' -> '0'; 'I', 'L' -> '1'; else -> u }
        return if (ALPHABET.indexOf(m) >= 0) m else null
    }

    /** Spaces, dashes (any kind), NBSP and zero-width characters that chat apps insert. */
    fun isSeparator(c: Char): Boolean =
        c.isWhitespace() || c == '-' || c in '‐'..'―' || c == '−' || c == ' ' || c in '​'..'‍' || c == '﻿'
}

enum class LicensePlan(val code: Int, val label: L) {
    MONTHLY(1, L("Monthly plan", "मासिक प्लान")),
    QUARTERLY(2, L("Quarterly plan", "तिमाही प्लान")),
    HALF_YEARLY(3, L("Half-yearly plan", "छमाही प्लान")),
    YEARLY(4, L("Yearly plan", "सालाना प्लान")),
    TWO_YEARS(5, L("2-year plan", "2 साल का प्लान")),
    CUSTOM(6, L("Activated", "चालू")),
    LIFETIME(9, L("Lifetime plan", "लाइफ़टाइम प्लान"));

    companion object { fun of(code: Int) = entries.firstOrNull { it.code == code } ?: CUSTOM }
}

class LicenseKey(
    val version: Int,
    val keyId: Int,
    val planCode: Int,
    val deviceHash: ByteArray,
    val issuedEpochDay: Long,
    /** Last valid calendar day (epoch day). [Long.MAX_VALUE] = lifetime. */
    val expiryEpochDay: Long,
    val serial: Long,
) {
    val lifetime get() = expiryEpochDay == Long.MAX_VALUE
    val plan get() = LicensePlan.of(planCode)
    val expiryDate: LocalDate? get() = if (lifetime) null else LocalDate.ofEpochDay(expiryEpochDay)
}

enum class KeyProblem { NOT_FOUND, DAMAGED, UNKNOWN_SIGNER, BAD_SIGNATURE, OTHER_DEVICE }

sealed interface KeyCheck {
    class Valid(val key: LicenseKey, val canonical: String) : KeyCheck
    class Invalid(val problem: KeyProblem) : KeyCheck
}

object LicenseCodec {
    const val PREFIX = "TLX1"
    const val PAYLOAD_LEN = 19
    const val SIG_LEN = 64
    const val TOTAL_LEN = PAYLOAD_LEN + SIG_LEN
    const val SYMBOLS = (TOTAL_LEN * 8 + 4) / 5     // 133
    const val DAY_BASE = 19723L                     // 2024-01-01
    private const val LIFETIME_DAY = 0xFFFF

    fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

    /** 8-byte device fingerprint from Android's per-app device id (survives reinstall, changes on factory reset). */
    fun deviceHash(androidId: String): ByteArray = sha256("TellexPOS-device-v1:$androidId".toByteArray()).copyOf(8)

    /** "K7Q2M-9XMAP-4RZT": 13 symbols of the hash + 1 check symbol. */
    fun deviceCode(hash: ByteArray): String {
        require(hash.size == 8)
        val s = Crockford.encode(hash) + checkSymbol(hash)
        return "${s.substring(0, 5)}-${s.substring(5, 10)}-${s.substring(10)}"
    }

    private fun checkSymbol(hash: ByteArray) = Crockford.ALPHABET[(sha256(hash)[0].toInt() and 0xFF) shr 3]

    fun parseDeviceCode(code: String): ByteArray? {
        val sb = StringBuilder()
        for (c in code) { if (Crockford.isSeparator(c)) continue; sb.append(Crockford.normalize(c) ?: return null) }
        if (sb.length != 14) return null
        val h = Crockford.decode(sb.substring(0, 13), 8) ?: return null
        return if (checkSymbol(h) == sb[13]) h else null
    }

    /** Finds the key anywhere in [text] (a whole forwarded WhatsApp message is fine). */
    fun extract(text: String): Pair<ByteArray?, KeyProblem?> {
        val start = text.indexOf(PREFIX, ignoreCase = true)
        if (start < 0) return null to KeyProblem.NOT_FOUND
        val sb = StringBuilder(SYMBOLS)
        var i = start + PREFIX.length
        while (i < text.length && sb.length < SYMBOLS) {
            val c = text[i++]
            if (Crockford.isSeparator(c)) continue
            sb.append(Crockford.normalize(c) ?: break)
        }
        if (sb.length < SYMBOLS) return null to KeyProblem.DAMAGED
        val bytes = Crockford.decode(sb, TOTAL_LEN) ?: return null to KeyProblem.DAMAGED
        return bytes to null
    }

    fun format(raw: ByteArray): String = PREFIX + "-" + Crockford.encode(raw).chunked(5).joinToString("-")

    fun encodePayload(k: LicenseKey): ByteArray {
        val b = ByteArray(PAYLOAD_LEN)
        b[0] = k.version.toByte(); b[1] = k.keyId.toByte(); b[2] = k.planCode.toByte()
        k.deviceHash.copyInto(b, 3)
        putU16(b, 11, (k.issuedEpochDay - DAY_BASE).toInt())
        putU16(b, 13, if (k.lifetime) LIFETIME_DAY else (k.expiryEpochDay - DAY_BASE).toInt())
        val s = k.serial
        b[15] = (s shr 24).toByte(); b[16] = (s shr 16).toByte(); b[17] = (s shr 8).toByte(); b[18] = s.toByte()
        return b
    }

    fun decodePayload(b: ByteArray): LicenseKey? {
        if (b.size != PAYLOAD_LEN || b[0].toInt() != 1) return null
        val exp = u16(b, 13)
        return LicenseKey(
            version = 1, keyId = b[1].toInt() and 0xFF, planCode = b[2].toInt() and 0xFF, deviceHash = b.copyOfRange(3, 11),
            issuedEpochDay = DAY_BASE + u16(b, 11),
            expiryEpochDay = if (exp == LIFETIME_DAY) Long.MAX_VALUE else DAY_BASE + exp,
            serial = ((b[15].toLong() and 0xFF) shl 24) or ((b[16].toLong() and 0xFF) shl 16) or ((b[17].toLong() and 0xFF) shl 8) or (b[18].toLong() and 0xFF),
        )
    }

    fun publicKey(spkiB64: String): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(spkiB64)))

    fun check(text: String, keys: Map<Int, PublicKey>, deviceHash: ByteArray): KeyCheck {
        val (raw, problem) = extract(text)
        if (raw == null) return KeyCheck.Invalid(problem ?: KeyProblem.DAMAGED)
        val payload = raw.copyOfRange(0, PAYLOAD_LEN)
        val key = decodePayload(payload) ?: return KeyCheck.Invalid(KeyProblem.DAMAGED)
        val pub = keys[key.keyId] ?: return KeyCheck.Invalid(KeyProblem.UNKNOWN_SIGNER)
        val ok = runCatching {
            Signature.getInstance("SHA256withECDSA").run { initVerify(pub); update(payload); verify(p1363ToDer(raw.copyOfRange(PAYLOAD_LEN, TOTAL_LEN))) }
        }.getOrDefault(false)
        if (!ok) return KeyCheck.Invalid(KeyProblem.BAD_SIGNATURE)
        if (!MessageDigest.isEqual(key.deviceHash, deviceHash)) return KeyCheck.Invalid(KeyProblem.OTHER_DEVICE)
        return KeyCheck.Valid(key, format(raw))
    }

    /** WebCrypto signs as r||s; Java verifies ASN.1 DER. */
    fun p1363ToDer(sig: ByteArray): ByteArray {
        require(sig.size == SIG_LEN)
        fun derInt(x: ByteArray): ByteArray {
            var i = 0
            while (i < x.size - 1 && x[i].toInt() == 0) i++
            var v = x.copyOfRange(i, x.size)
            if (v[0].toInt() and 0x80 != 0) v = byteArrayOf(0) + v
            return byteArrayOf(0x02, v.size.toByte()) + v
        }
        val body = derInt(sig.copyOfRange(0, 32)) + derInt(sig.copyOfRange(32, 64))
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    private fun putU16(b: ByteArray, o: Int, v: Int) {
        require(v in 0..0xFFFF) { "Date out of range" }
        b[o] = (v shr 8).toByte(); b[o + 1] = v.toByte()
    }
}

enum class LicenseKind { TRIAL, ACTIVE, GRACE, EXPIRED }

/** What the policy needs to know; [key] is already verified for this device (or null). */
class LicenseFacts(val trialStartedAt: Long, val key: LicenseKey?, val lastSeenAt: Long, val clockOffsetMs: Long)

class LicenseStatus(
    val kind: LicenseKind,
    /** No activation key yet (trial, or trial over). */
    val onTrial: Boolean,
    val key: LicenseKey?,
    /** TRIAL: whole days left (1..7). ACTIVE: days after today until the plan ends (0 = ends today). GRACE: grace days after today. */
    val daysLeft: Int,
    val trialEndsAt: Long,
    /** Billing stops at this moment (trial end, or end of the last grace day). */
    val usableUntil: Long,
    val clockBack: Boolean,
    /** Device time + accepted clock corrections; never goes backwards. */
    val effectiveNow: Long,
) {
    val canSell get() = !clockBack && kind != LicenseKind.EXPIRED
    val lifetime get() = key?.lifetime == true
    val graceEnds: LocalDate? get() = key?.expiryDate?.plusDays(BrandConfig.GRACE_DAYS.toLong())

    /** Show the home banner? Trial always; paid plans only near the end. */
    val needsAttention get() = clockBack || kind != LicenseKind.ACTIVE || (!lifetime && daysLeft < BrandConfig.REMIND_DAYS)

    /** Red instead of amber. */
    val urgent get() = clockBack || kind == LicenseKind.EXPIRED || kind == LicenseKind.GRACE || daysLeft <= 2
}

object LicensePolicy {
    const val DAY_MS = 86_400_000L
    /** Small clock corrections (network time sync) are normal; only a bigger jump back counts as tampering. */
    const val CLOCK_TOLERANCE_MS = 10 * 60_000L
    /** A day that was started while the plan was valid may keep billing this long after it ends. */
    const val OPEN_DAY_ALLOWANCE_MS = DAY_MS

    fun status(f: LicenseFacts, rawNow: Long, zone: ZoneId): LicenseStatus {
        val now = rawNow + f.clockOffsetMs
        val clockBack = now < f.lastSeenAt - CLOCK_TOLERANCE_MS
        val trialEnd = f.trialStartedAt + BrandConfig.TRIAL_DAYS * DAY_MS
        val key = f.key
        if (key == null) {
            val left = trialEnd - now
            return if (left > 0) LicenseStatus(LicenseKind.TRIAL, true, null, ((left + DAY_MS - 1) / DAY_MS).toInt(), trialEnd, trialEnd, clockBack, now)
            else LicenseStatus(LicenseKind.EXPIRED, true, null, 0, trialEnd, trialEnd, clockBack, now)
        }
        if (key.lifetime) return LicenseStatus(LicenseKind.ACTIVE, false, key, Int.MAX_VALUE, trialEnd, Long.MAX_VALUE, clockBack, now)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toEpochDay()
        val graceEnd = key.expiryEpochDay + BrandConfig.GRACE_DAYS
        val usableUntil = LocalDate.ofEpochDay(graceEnd + 1).atStartOfDay(zone).toInstant().toEpochMilli()
        val (kind, left) = when {
            today <= key.expiryEpochDay -> LicenseKind.ACTIVE to (key.expiryEpochDay - today)
            today <= graceEnd -> LicenseKind.GRACE to (graceEnd - today)
            else -> LicenseKind.EXPIRED to 0L
        }
        return LicenseStatus(kind, false, key, left.toInt(), trialEnd, usableUntil, clockBack, now)
    }

    /** May billing continue right now? Allows a day that was already open to finish service. */
    fun canSell(s: LicenseStatus, openDayStartedAt: Long?): Boolean {
        if (s.clockBack) return false
        if (s.canSell) return true
        return openDayStartedAt != null && openDayStartedAt < s.usableUntil && s.effectiveNow < s.usableUntil + OPEN_DAY_ALLOWANCE_MS
    }
}
