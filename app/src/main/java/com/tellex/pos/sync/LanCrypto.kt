package com.tellex.pos.sync

import com.tellex.pos.core.Crypto
import kotlinx.serialization.Serializable
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/*
 * Waiter phone <-> main device security (no Android imports; unit-tested).
 *
 * Pairing (one time, while the main device shows a QR / code):
 *   phone  -> box : name, ephemeral P-256 public key A, HMAC(secret, "pair-1" | A | name)
 *   box    -> phone: deviceId, ephemeral public key B, HMAC(secret, "pair-2" | B | A | deviceId)
 *   both   : K = HKDF(ECDH(A,B), salt = SHA-256(secret), info = "tellex-waiter-v1|deviceId")
 * A WiFi eavesdropper cannot compute K (ECDH). The HMACs prove both sides saw the same one-time secret
 * (the QR carries 128 bits; the manual 6-digit code is single-use, short-lived and limited to 3 tries).
 *
 * After pairing every request/response is AES-256-GCM with K. The device id, a strictly increasing
 * counter and the direction are bound as associated data, so a message cannot be replayed, re-ordered
 * into another device's stream, or turned into a response.
 */
object LanCrypto {
    private val b64 = Base64.getEncoder()
    private val unb64 = Base64.getDecoder()
    fun enc(b: ByteArray): String = b64.encodeToString(b)
    fun dec(s: String): ByteArray = unb64.decode(s)

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach { p ->
            mac.update(byteArrayOf((p.size ushr 24).toByte(), (p.size ushr 16).toByte(), (p.size ushr 8).toByte(), p.size.toByte()))
            mac.update(p)
        }
        return mac.doFinal()
    }

    /** RFC 5869 HKDF-SHA256. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int = 32): ByteArray {
        val prk = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(salt, "HmacSHA256")); doFinal(ikm) }
        val out = ByteArray(len)
        var t = ByteArray(0); var pos = 0; var i = 1
        while (pos < len) {
            t = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(prk, "HmacSHA256")); update(t); update(info); update(i.toByte()); doFinal() }
            val n = minOf(t.size, len - pos); t.copyInto(out, pos, 0, n); pos += n; i++
        }
        return out
    }

    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    fun publicB64(kp: KeyPair): String = enc(kp.public.encoded)

    fun ecdh(priv: PrivateKey, peerPublicB64: String): ByteArray {
        val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(dec(peerPublicB64)))
        return KeyAgreement.getInstance("ECDH").run { init(priv); doPhase(pub, true); generateSecret() }
    }

    private fun s(x: String) = x.toByteArray(Charsets.UTF_8)
    fun clientProof(secret: String, pubA: String, name: String) = hmac(s(secret), s("tlx-pair-1"), s(pubA), s(name))
    fun serverProof(secret: String, pubB: String, pubA: String, deviceId: Long) = hmac(s(secret), s("tlx-pair-2"), s(pubB), s(pubA), s(deviceId.toString()))
    fun sessionKey(shared: ByteArray, secret: String, deviceId: Long) = hkdf(shared, Crypto.sha256(s(secret)), s("tellex-waiter-v1|$deviceId"))
}

/** Encrypted request from a waiter phone. [n] must be larger than every earlier counter from that device. */
@Serializable class SealedRequest(val d: Long, val n: Long, val c: String)
@Serializable class SealedResponse(val c: String)

/** What travels inside the envelope: an ordinary API call. */
@Serializable class InnerRequest(val m: String, val p: String, val b: String = "", val s: String = "")
@Serializable class InnerResponse(val st: Int, val b: String, val tok: String? = null)

object Envelope {
    private fun aad(dir: String, device: Long, counter: Long) = "tlx1|$dir|$device|$counter".toByteArray()

    fun sealRequest(key: ByteArray, device: Long, counter: Long, plain: String) =
        SealedRequest(device, counter, LanCrypto.enc(Crypto.aesGcmEncrypt(key, plain.toByteArray(), aad("req", device, counter))))

    /** Throws if the message was changed or sealed with another key/device/counter. */
    fun openRequest(key: ByteArray, r: SealedRequest): String =
        String(Crypto.aesGcmDecrypt(key, LanCrypto.dec(r.c), aad("req", r.d, r.n)))

    fun sealResponse(key: ByteArray, device: Long, counter: Long, plain: String) =
        SealedResponse(LanCrypto.enc(Crypto.aesGcmEncrypt(key, plain.toByteArray(), aad("res", device, counter))))

    fun openResponse(key: ByteArray, device: Long, counter: Long, r: SealedResponse): String =
        String(Crypto.aesGcmDecrypt(key, LanCrypto.dec(r.c), aad("res", device, counter)))
}
