package com.tellex.pos.core

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object Crypto {
    private val rng = SecureRandom()

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    fun pbkdf2(secret: CharArray, salt: ByteArray, iterations: Int, keyLenBits: Int = 256): ByteArray {
        val spec = PBEKeySpec(secret, salt, iterations, keyLenBits)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    /** AES-256-GCM. Output = iv(12) || ciphertext+tag. */
    fun aesGcmEncrypt(key: ByteArray, plain: ByteArray, aad: ByteArray? = null): ByteArray {
        val iv = randomBytes(12)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        if (aad != null) c.updateAAD(aad)
        return iv + c.doFinal(plain)
    }

    fun aesGcmDecrypt(key: ByteArray, blob: ByteArray, aad: ByteArray? = null): ByteArray {
        require(blob.size > 12 + 16) { "Corrupt data" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob, 0, 12))
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(blob, 12, blob.size - 12)
    }

    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
    fun unhex(s: String): ByteArray {
        require(s.length % 2 == 0)
        return ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}

/** PIN hashing: PBKDF2-HMAC-SHA256 with per-user random salt. */
object PinHasher {
    const val ITERATIONS = 40_000 // tuned for low-end tablets (~150-300ms); DB itself is encrypted at rest

    data class Hashed(val hashHex: String, val saltHex: String)

    fun hash(pin: String): Hashed {
        val salt = Crypto.randomBytes(16)
        val h = Crypto.pbkdf2(pin.toCharArray(), salt, ITERATIONS)
        return Hashed(Crypto.hex(h), Crypto.hex(salt))
    }

    fun verify(pin: String, hashHex: String, saltHex: String): Boolean {
        val h = Crypto.pbkdf2(pin.toCharArray(), Crypto.unhex(saltHex), ITERATIONS)
        return Crypto.constantTimeEquals(h, Crypto.unhex(hashHex))
    }

    fun isValidPin(pin: String, length: Int): Boolean =
        pin.length == length && pin.all { it.isDigit() } && !isTrivial(pin)

    /** Reject 0000, 1111, 1234, 4321, 123456 etc. */
    fun isTrivial(pin: String): Boolean {
        if (pin.toSet().size == 1) return true
        val asc = "0123456789"
        val desc = asc.reversed()
        return asc.contains(pin) || desc.contains(pin)
    }
}
