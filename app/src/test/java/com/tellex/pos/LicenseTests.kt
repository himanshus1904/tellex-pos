package com.tellex.pos

import com.tellex.pos.core.BrandConfig
import com.tellex.pos.core.Crockford
import com.tellex.pos.core.KeyCheck
import com.tellex.pos.core.KeyProblem
import com.tellex.pos.core.LicenseCodec
import com.tellex.pos.core.LicenseFacts
import com.tellex.pos.core.LicenseKey
import com.tellex.pos.core.LicenseKind
import com.tellex.pos.core.LicensePolicy
import com.tellex.pos.data.db.AppDatabase
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.LocalDate
import java.time.ZoneId
import java.util.Properties
import kotlin.random.Random

/** Signs like WebCrypto does (r||s), so the test exercises the same path as License Manager keys. */
private fun issue(priv: PrivateKey, k: LicenseKey): String {
    val payload = LicenseCodec.encodePayload(k)
    val der = Signature.getInstance("SHA256withECDSA").run { initSign(priv); update(payload); sign() }
    return LicenseCodec.format(payload + derToP1363(der))
}

private fun derToP1363(der: ByteArray): ByteArray {
    var i = 2
    fun int(): ByteArray {
        check(der[i].toInt() == 0x02); val len = der[i + 1].toInt(); val v = der.copyOfRange(i + 2, i + 2 + len); i += 2 + len
        val t = v.dropWhile { it.toInt() == 0 }.toByteArray()
        return ByteArray(32 - t.size) + t
    }
    return int() + int()
}

private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

class LicenseCodecTest {
    private val kp = keyPair()
    private val pubs = mapOf(1 to kp.public)
    private val dev = LicenseCodec.deviceHash("device-A")
    private fun key(exp: LocalDate? = LocalDate.of(2027, 11, 30), serial: Long = 4_000_000_000L, device: ByteArray = dev, kid: Int = 1) = LicenseKey(
        1, kid, 4, device, LocalDate.of(2026, 11, 25).toEpochDay(), exp?.toEpochDay() ?: Long.MAX_VALUE, serial,
    )

    @Test fun base32RoundTrip() {
        repeat(200) {
            val b = Random.nextBytes(Random.nextInt(1, 90))
            assertArrayEquals(b, Crockford.decode(Crockford.encode(b), b.size))
        }
    }

    @Test fun roundTripAndFields() {
        val text = issue(kp.private, key())
        assertTrue(text.startsWith("TLX1-"))
        val v = LicenseCodec.check(text, pubs, dev) as KeyCheck.Valid
        assertEquals(4_000_000_000L, v.key.serial)
        assertEquals(LocalDate.of(2027, 11, 30), v.key.expiryDate)
        assertEquals(LocalDate.of(2026, 11, 25).toEpochDay(), v.key.issuedEpochDay)
        assertEquals(text, v.canonical)
    }

    @Test fun manyRandomSignaturesVerify() {
        // r or s with a leading zero / high bit exercises the DER conversion
        repeat(150) { i -> assertTrue(LicenseCodec.check(issue(kp.private, key(serial = i.toLong())), pubs, dev) is KeyCheck.Valid) }
    }

    @Test fun lifetime() {
        val v = LicenseCodec.check(issue(kp.private, key(exp = null)), pubs, dev) as KeyCheck.Valid
        assertTrue(v.key.lifetime); assertNull(v.key.expiryDate)
    }

    @Test fun foundInsideAForwardedMessage() {
        val text = issue(kp.private, key())
        val msg = "Namaste ji,\nYour key:\n\n*" + text.lowercase().replace('0', 'o').replace("-", "‑ ").chunked(40).joinToString("\n") + "*\nThanks — Tellex"
        assertTrue(LicenseCodec.check(msg, pubs, dev) is KeyCheck.Valid)
    }

    @Test fun rejectsTamperedWrongDeviceUnknownSigner() {
        val text = issue(kp.private, key())
        // change one symbol in the payload (e.g. try to extend the date)
        val syms = text.removePrefix("TLX1-").replace("-", "")
        val i = 22
        val flipped = "TLX1-" + syms.substring(0, i) + (if (syms[i] == '2') '3' else '2') + syms.substring(i + 1)
        assertEquals(KeyProblem.BAD_SIGNATURE, (LicenseCodec.check(flipped, pubs, dev) as KeyCheck.Invalid).problem)
        assertEquals(KeyProblem.OTHER_DEVICE, (LicenseCodec.check(text, pubs, LicenseCodec.deviceHash("device-B")) as KeyCheck.Invalid).problem)
        assertEquals(KeyProblem.UNKNOWN_SIGNER, (LicenseCodec.check(text, mapOf(2 to kp.public), dev) as KeyCheck.Invalid).problem)
        assertEquals(KeyProblem.BAD_SIGNATURE, (LicenseCodec.check(text, mapOf(1 to keyPair().public), dev) as KeyCheck.Invalid).problem)
        assertEquals(KeyProblem.DAMAGED, (LicenseCodec.check(text.dropLast(4), pubs, dev) as KeyCheck.Invalid).problem)
        assertEquals(KeyProblem.NOT_FOUND, (LicenseCodec.check("hello", pubs, dev) as KeyCheck.Invalid).problem)
    }

    @Test fun deviceCodeCheckSymbol() {
        val code = LicenseCodec.deviceCode(dev)
        assertTrue(Regex("[0-9A-Z]{5}-[0-9A-Z]{5}-[0-9A-Z]{4}").matches(code))
        assertArrayEquals(dev, LicenseCodec.parseDeviceCode(code.lowercase().replace("-", " ")))
        var caught = 0
        repeat(300) {
            val c = LicenseCodec.deviceCode(Random.nextBytes(8))
            val typo = c.substring(0, 7) + (if (c[7] == 'Z') 'Y' else 'Z') + c.substring(8)
            if (LicenseCodec.parseDeviceCode(typo) == null) caught++
        }
        assertTrue("typo detection $caught/300", caught > 270)
    }

    /** Keys issued by tools/license-manager.html (its own JS core, the real signing key) verify in the app. */
    @Test fun crossCheckWithLicenseManager() {
        val p = Properties().apply { LicenseCodecTest::class.java.classLoader!!.getResourceAsStream("license_crosscheck.properties")!!.use { load(it) } }
        val device = LicenseCodec.deviceHash(p.getProperty("androidId"))
        assertEquals(p.getProperty("deviceCode"), LicenseCodec.deviceCode(device))
        val real = BrandConfig.LICENSE_PUBLIC_KEYS.mapValues { LicenseCodec.publicKey(it.value) }
        val yearly = LicenseCodec.check(p.getProperty("yearly"), real, device) as KeyCheck.Valid
        assertEquals(123456789L, yearly.key.serial)
        assertEquals(LocalDate.of(2027, 11, 24), yearly.key.expiryDate)
        assertEquals(4, yearly.key.planCode)
        val life = LicenseCodec.check(p.getProperty("lifetime"), real, device) as KeyCheck.Valid
        assertTrue(life.key.lifetime)
        assertTrue(LicenseCodec.check(p.getProperty("yearly"), real, LicenseCodec.deviceHash("someone-else")) is KeyCheck.Invalid)
    }
}

class LicensePolicyTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val day = LicensePolicy.DAY_MS
    private fun at(y: Int, m: Int, d: Int, h: Int = 12) = LocalDate.of(y, m, d).atTime(h, 0).atZone(zone).toInstant().toEpochMilli()
    private fun key(exp: LocalDate?) = LicenseKey(1, 1, 4, ByteArray(8), LocalDate.of(2026, 1, 1).toEpochDay(), exp?.toEpochDay() ?: Long.MAX_VALUE, 1)
    private fun facts(start: Long, key: LicenseKey? = null, seen: Long = start, offset: Long = 0) = LicenseFacts(start, key, seen, offset)

    @Test fun trialCountsDownAndEnds() {
        val start = at(2026, 11, 25, 10)
        val s0 = LicensePolicy.status(facts(start), start, zone)
        assertEquals(LicenseKind.TRIAL, s0.kind); assertEquals(BrandConfig.TRIAL_DAYS, s0.daysLeft); assertTrue(s0.canSell)
        val s6 = LicensePolicy.status(facts(start), start + 6 * day + 1, zone)
        assertEquals(1, s6.daysLeft); assertTrue(s6.urgent)
        val end = LicensePolicy.status(facts(start), start + 7 * day, zone)
        assertEquals(LicenseKind.EXPIRED, end.kind); assertTrue(end.onTrial); assertFalse(end.canSell)
    }

    @Test fun activeGraceExpiredAcrossMonthEnd() {
        val k = key(LocalDate.of(2027, 2, 28))
        val f = facts(at(2026, 1, 1), k)
        assertEquals(LicenseKind.ACTIVE, LicensePolicy.status(f, at(2027, 2, 28, 23), zone).kind)
        assertEquals(0, LicensePolicy.status(f, at(2027, 2, 28), zone).daysLeft)
        assertEquals(6, LicensePolicy.status(f, at(2027, 2, 22), zone).daysLeft)
        assertTrue(LicensePolicy.status(f, at(2027, 2, 22), zone).needsAttention)
        assertFalse(LicensePolicy.status(f, at(2027, 2, 1), zone).needsAttention)
        val g1 = LicensePolicy.status(f, at(2027, 3, 1), zone)
        assertEquals(LicenseKind.GRACE, g1.kind); assertTrue(g1.canSell); assertEquals(2, g1.daysLeft)
        assertEquals(LicenseKind.GRACE, LicensePolicy.status(f, at(2027, 3, 3, 23), zone).kind)
        val ex = LicensePolicy.status(f, at(2027, 3, 4, 0), zone)
        assertEquals(LicenseKind.EXPIRED, ex.kind); assertFalse(ex.canSell); assertFalse(ex.onTrial)
        assertEquals(at(2027, 3, 4, 0), ex.usableUntil)
    }

    @Test fun leapYear() {
        val f = facts(at(2026, 1, 1), key(LocalDate.of(2028, 2, 29)))
        assertEquals(LicenseKind.ACTIVE, LicensePolicy.status(f, at(2028, 2, 29), zone).kind)
        assertEquals(LicenseKind.GRACE, LicensePolicy.status(f, at(2028, 3, 1), zone).kind)
    }

    @Test fun lifetimeNeverEnds() {
        val s = LicensePolicy.status(facts(at(2026, 1, 1), key(null)), at(2060, 1, 1), zone)
        assertEquals(LicenseKind.ACTIVE, s.kind); assertFalse(s.needsAttention); assertTrue(s.canSell)
    }

    @Test fun clockMovedBackIsCaughtSmallDriftIsNot() {
        val start = at(2026, 11, 25)
        val seen = start + 3 * day
        assertTrue(LicensePolicy.status(facts(start, seen = seen), seen - 2 * day, zone).clockBack)
        assertFalse(LicensePolicy.status(facts(start, seen = seen), seen - 5 * 60_000, zone).clockBack)
        assertFalse(LicensePolicy.status(facts(start, seen = seen), seen - 2 * day, zone).canSell)
    }

    @Test fun acceptedClockCorrectionCannotExtendTrial() {
        // device saw day 6, owner moved the clock back 5 days and "accepted" it: offset keeps license time on day 6
        val start = at(2026, 11, 25)
        val seen = start + 6 * day
        val raw = seen - 5 * day
        val s = LicensePolicy.status(facts(start, seen = seen, offset = seen - raw), raw, zone)
        assertFalse(s.clockBack); assertEquals(1, s.daysLeft)
    }

    @Test fun openDayMayFinishServiceForOneDay() {
        val start = at(2026, 11, 25, 10)
        val end = start + 7 * day
        val f = facts(start)
        val after2h = LicensePolicy.status(f, end + 2 * 3_600_000, zone)
        assertFalse(after2h.canSell)
        assertTrue(LicensePolicy.canSell(after2h, end - 3_600_000))         // day opened before the end
        assertFalse(LicensePolicy.canSell(after2h, end + 3_600_000))        // day opened after the end
        assertFalse(LicensePolicy.canSell(after2h, null))                   // no open day
        val after25h = LicensePolicy.status(f, end + 25 * 3_600_000, zone)
        assertFalse(LicensePolicy.canSell(after25h, end - 3_600_000))       // allowance is 24 h
    }
}

class SchemaRegistryTest {
    /** Restore accepts older backups only if every older schema's identity hash is registered. */
    @Test fun everyOlderSchemaIsRegistered() {
        val dir = File("schemas/com.tellex.pos.data.db.AppDatabase")
        assertTrue("schema dir missing: ${dir.absolutePath}", dir.isDirectory)
        val hashRe = Regex("\"identityHash\"\\s*:\\s*\"([0-9a-f]+)\"")
        dir.listFiles()!!.filter { it.extension == "json" }.forEach { f ->
            val v = f.nameWithoutExtension.toInt()
            val hash = hashRe.find(f.readText())!!.groupValues[1]
            if (v < AppDatabase.VERSION) assertEquals("schema $v", v, AppDatabase.OLDER_SCHEMAS[hash])
            else assertNull(AppDatabase.OLDER_SCHEMAS[hash])
        }
        assertNotNull(File(dir, "${AppDatabase.VERSION}.json").takeIf { it.exists() })
    }
}
