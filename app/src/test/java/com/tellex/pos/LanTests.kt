package com.tellex.pos

import com.tellex.pos.sync.Envelope
import com.tellex.pos.sync.LanCrypto
import com.tellex.pos.sync.SealedRequest
import com.tellex.pos.sync.server.LanServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanCryptoTest {
    @Test fun hkdfMatchesRfc5869Case1() {
        fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val okm = LanCrypto.hkdf(hex("0b".repeat(22)), hex("000102030405060708090a0b0c"), hex("f0f1f2f3f4f5f6f7f8f9"), 42)
        assertArrayEquals(hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"), okm)
    }

    @Test fun pairingBothSidesDeriveTheSameKey() {
        val secret = "K7Q2M9XMAPRZT4V6WJ8N0B3C1D"
        val phone = LanCrypto.newKeyPair(); val box = LanCrypto.newKeyPair()
        val pubA = LanCrypto.publicB64(phone); val pubB = LanCrypto.publicB64(box)
        // phone proves it saw the code, box checks
        val proof = LanCrypto.clientProof(secret, pubA, "Raju phone")
        assertArrayEquals(proof, LanCrypto.clientProof(secret, pubA, "Raju phone"))
        assertFalse(proof.contentEquals(LanCrypto.clientProof("123456", pubA, "Raju phone")))
        assertFalse(proof.contentEquals(LanCrypto.clientProof(secret, pubA, "Other name")))
        // both derive K
        val kBox = LanCrypto.sessionKey(LanCrypto.ecdh(box.private, pubA), secret, 7)
        val kPhone = LanCrypto.sessionKey(LanCrypto.ecdh(phone.private, pubB), secret, 7)
        assertArrayEquals(kBox, kPhone)
        assertEquals(32, kBox.size)
        // an eavesdropper with its own key pair gets something else
        val eve = LanCrypto.newKeyPair()
        assertFalse(kBox.contentEquals(LanCrypto.sessionKey(LanCrypto.ecdh(eve.private, pubA), secret, 7)))
        // key is bound to the device id
        assertFalse(kBox.contentEquals(LanCrypto.sessionKey(LanCrypto.ecdh(box.private, pubA), secret, 8)))
        // server proof binds both public keys and the id
        assertFalse(LanCrypto.serverProof(secret, pubB, pubA, 7).contentEquals(LanCrypto.serverProof(secret, pubB, pubA, 8)))
    }
}

class EnvelopeTest {
    private val key = ByteArray(32) { it.toByte() }
    private val body = """{"m":"POST","p":"/api/order/submit","b":"{}"}"""

    @Test fun roundTrip() {
        val r = Envelope.sealRequest(key, 5, 1000, body)
        assertEquals(body, Envelope.openRequest(key, r))
        val res = Envelope.sealResponse(key, 5, 1000, "ok")
        assertEquals("ok", Envelope.openResponse(key, 5, 1000, res))
        assertNotEquals(Envelope.sealRequest(key, 5, 1000, body).c, r.c) // fresh IV each time
    }

    private fun fails(block: () -> Unit) = assertTrue(runCatching(block).isFailure)

    @Test fun rejectsTamperingAndReuse() {
        val r = Envelope.sealRequest(key, 5, 1000, body)
        val raw = LanCrypto.dec(r.c); raw[20] = (raw[20].toInt() xor 1).toByte()
        fails { Envelope.openRequest(key, SealedRequest(5, 1000, LanCrypto.enc(raw))) }        // changed bytes
        fails { Envelope.openRequest(key, SealedRequest(5, 1001, r.c)) }                         // counter changed (replay with new number)
        fails { Envelope.openRequest(key, SealedRequest(6, 1000, r.c)) }                         // sent as another device
        fails { Envelope.openRequest(ByteArray(32), r) }                                          // wrong key
        val res = Envelope.sealResponse(key, 5, 1000, "ok")
        fails { Envelope.openRequest(key, SealedRequest(5, 1000, res.c)) }                        // a response is not a request
        fails { Envelope.openResponse(key, 5, 1001, res) }                                        // response for another request
    }
}

class LanGuardTest {
    @Test fun onlyRestaurantNetwork() {
        listOf("127.0.0.1", "192.168.29.13", "10.0.0.5", "172.20.1.1", "169.254.3.4", "::1", "fd12:3456::1", "fe80::1%wlan0").forEach { assertTrue(it, LanServer.isPrivate(it)) }
        listOf("8.8.8.8", "103.21.244.1", "172.32.0.1", "2001:4860::8888", "", "example.com", "localhost").forEach { assertFalse(it, LanServer.isPrivate(it)) }
    }

    @Test fun hostHeaderBlocksDnsRebinding() {
        listOf("192.168.29.110:8686", "192.168.29.110", "localhost:8686", "tellex.local:8686", "[fe80::1]:8686").forEach { assertTrue(it, LanServer.isAllowedHost(it)) }
        listOf(null, "", "evil.com", "evil.com:8686", "192.168.1.5.evil.com", "attacker.example:8686").forEach { assertFalse("$it", LanServer.isAllowedHost(it)) }
    }
}
